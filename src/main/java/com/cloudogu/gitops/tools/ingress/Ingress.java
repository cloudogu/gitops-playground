package com.cloudogu.gitops.tools.ingress;

import com.cloudogu.gitops.application.context.DeploymentContext;
import com.cloudogu.gitops.application.orchestration.GitHandler;
import com.cloudogu.gitops.infrastructure.deployment.Deployer;
import com.cloudogu.gitops.infrastructure.git.GitRepo;
import com.cloudogu.gitops.infrastructure.helm.HelmClient;
import com.cloudogu.gitops.infrastructure.kubernetes.api.K8sClient;
import com.cloudogu.gitops.tools.common.AbstractMappedTool;
import com.cloudogu.gitops.tools.common.CrdBootstrap;
import com.cloudogu.gitops.tools.common.ImagePullSecretCreator;
import com.cloudogu.gitops.utils.AirGappedUtils;
import com.cloudogu.gitops.utils.ClusterResourcesCopyFilter;
import com.cloudogu.gitops.utils.FileSystemUtils;
import com.cloudogu.gitops.utils.MapUtils;
import com.cloudogu.gitops.utils.TemplatingEngine;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingAdmissionPolicy;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingAdmissionPolicyBinding;
import freemarker.template.Configuration;
import freemarker.template.DefaultObjectWrapperBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.micronaut.core.annotation.Order;
import jakarta.inject.Singleton;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Singleton
@Order(150)
@Slf4j
public class Ingress extends AbstractMappedTool<IngressToolConfig> implements CrdBootstrap {

	public static final String HELM_VALUES_PATH = "argocd/cluster-resources/apps/traefik/templates/values.ftl.yaml";

	private static final String CLUSTER_RESOURCES_SOURCE_DIR = "argocd/cluster-resources";
	private static final String TOOL_NAME = "traefik";
	private static final String RELEASE_NAME = "traefik";
	private static final String INGRESS_APP_PATH = "apps/traefik";
	private static final String NETWORK_POLICY_TEMPLATE =
		"argocd/cluster-resources/apps/traefik/templates/netpols/allow-required-access-to-traefik.ftl.yaml";
	private static final String NETWORK_POLICY_PATH =
		"apps/traefik/netpols/allow-required-access-to-traefik.yaml";

	// Gateway API CRDs are no longer shipped with chart!
	private static final String GATEWAY_API_CRD_VERSION = "v1.6.1";
	private static final String GATEWAY_API_CRD = "https://github.com/kubernetes-sigs/gateway-api/releases/download/" + GATEWAY_API_CRD_VERSION + "/standard-install.yaml";
	private static final String GATEWAY_GROUP = "gateway.networking.k8s.io";
	private static final String GATEWAY_ADMISSION_NAME = "safe-upgrades.gateway.networking.k8s.io";

	private static final Pattern CLUSTER_RBAC_KIND = Pattern.compile("(?m)^kind: (ClusterRole|ClusterRoleBinding)\\s*$");

	private final ImagePullSecretCreator imagePullSecretCreator;
	private final K8sClient k8sClient;
	private final HelmClient helmClient;

	@Getter
	@Setter
	private String namespace;

	public Ingress(
		FileSystemUtils fileSystemUtils,
		Deployer deployer,
		AirGappedUtils airGappedUtils,
		GitHandler gitHandler,
		ImagePullSecretCreator imagePullSecretCreator,
		IngressToolConfigMapper configMapper,
		K8sClient k8sClient,
		HelmClient helmClient) {
		super(configMapper);
		this.deployer = deployer;
		this.fileSystemUtils = fileSystemUtils;
		this.airGappedUtils = airGappedUtils;
		this.gitHandler = gitHandler;
		this.imagePullSecretCreator = imagePullSecretCreator;
		this.k8sClient = k8sClient;
		this.helmClient = helmClient;
	}

	@Override
	protected boolean isEnabled(IngressToolConfig config) {
		return config.active();
	}

	@Override
	protected void preDeploy() {
		this.namespace = activeNamespace(toolConfig());

		createImagePullSecret();
		applyClusterRbac();
		prepareIngressApp(repositoryWorkspace.getClusterResourcesRepository());
		prepareIngressNetworkPolicy(repositoryWorkspace.getClusterResourcesRepository());
	}

	@Override
	protected void deploy() {
		addHelmValuesData("config", toolConfig().templateConfig());
		deployHelmChart(TOOL_NAME, RELEASE_NAME, namespace, toolConfig().helm(), HELM_VALUES_PATH, context);
	}

	@Override
	protected void publishChanges() {
		publishClusterResourcesChanges(TOOL_NAME);
	}

	@Override
	protected String activeNamespace(IngressToolConfig config) {
		return config.namespace();
	}

	private void createImagePullSecret() {
		imagePullSecretCreator.createIfRequired(toolConfig().imagePullSecret(), namespace);
	}

	/**
	 * In operator mode Argo CD is registered namespaced and cannot sync cluster-scoped resources.
	 * Without the ClusterRole Traefik cannot watch Ingresses and answers every request with 404.
	 */
	private void applyClusterRbac() {
		if (!toolConfig().operator()) {
			return;
		}

		Map<String, Object> templateData = new HashMap<>();
		templateData.put(
			"statics",
			new DefaultObjectWrapperBuilder(Configuration.VERSION_2_3_32).build().getStaticModels()
		);
		templateData.put("config", toolConfig().templateConfig());
		Map<String, Object> helmValues = new HashMap<>(templateToMap(HELM_VALUES_PATH, templateData));
		MapUtils.deepMerge(toolConfig().helm().values(), helmValues);

		Map<String, Object> helmArguments = new HashMap<>();
		helmArguments.put("values", fileSystemUtils.writeTempFile(helmValues).toString());
		helmArguments.put("namespace", namespace);
		// helm template has no cluster access; the chart fails rendering its ServiceMonitor without this API
		helmArguments.put("api-versions", "monitoring.coreos.com/v1");
		String chartOrPath;
		if (toolConfig().airgapped()) {
			chartOrPath = Path.of(toolConfig().helm().localHelmChartFolder(), toolConfig().helm().chart()).toString();
		} else {
			helmClient.addRepo(TOOL_NAME, toolConfig().helm().repoURL());
			chartOrPath = TOOL_NAME + "/" + toolConfig().helm().chart();
			helmArguments.put("version", toolConfig().helm().version());
		}

		// Split the YAML stream into documents so each resource can be filtered by kind.
		String extractFromInlineMultiYamls = "(?m)^---\\s*$";
		String clusterRbac = Arrays.stream(helmClient.template(RELEASE_NAME, chartOrPath, helmArguments).split(
									   extractFromInlineMultiYamls))
								   .filter(document -> CLUSTER_RBAC_KIND.matcher(document).find())
								   .collect(Collectors.joining("\n---\n"));

		Path rbacFile = fileSystemUtils.createTempFile();
		try {
			Files.writeString(rbacFile, clusterRbac);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to write Traefik cluster RBAC to temp file", e);
		}
		log.debug("Applying Traefik ClusterRole and ClusterRoleBinding from path {}", rbacFile);
		k8sClient.applyYaml(rbacFile.toString());
	}

	private void prepareIngressNetworkPolicy(GitRepo clusterResourcesRepo) {
		Path networkPolicyPath = Path.of(clusterResourcesRepo.getAbsoluteLocalRepoTmpDir(), NETWORK_POLICY_PATH);
		if (!toolConfig().netpols()) {
			FileSystemUtils.deleteFile(networkPolicyPath.toString());
			return;
		}

		try {
			String networkPolicyYaml = new TemplatingEngine().template(
				new File(NETWORK_POLICY_TEMPLATE),
				Map.of(
					"namespace", namespace,
					"monitoringActive", toolConfig().monitoringActive(),
					"monitoringNamespace", toolConfig().monitoringNamespace()
				)
			);
			clusterResourcesRepo.writeFile(NETWORK_POLICY_PATH, networkPolicyYaml);
		} catch (Exception e) {
			throw new RuntimeException("Failed to generate Traefik NetworkPolicy", e);
		}
	}

	private static void prepareIngressApp(GitRepo clusterResourcesRepo) {
		log.debug("Preparing ingress repository content in {}", clusterResourcesRepo.getRepoTarget());

		clusterResourcesRepo.copyDirectoryContents(
			CLUSTER_RESOURCES_SOURCE_DIR,
			ClusterResourcesCopyFilter.forSubDir(CLUSTER_RESOURCES_SOURCE_DIR, INGRESS_APP_PATH)
		);
	}

	@Override
	public void bootstrapCrds(DeploymentContext context) {
		IngressToolConfig config = mapConfig(context);
		if (!isEnabled(config) || config.skipCrds()) {
			return;
		}

		String source = gatewayApiBundleLocation(config);
		log.debug("Bootstrapping Gateway API CRDs before tool deployment from {}", source);
		List<HasMetadata> bundle = k8sClient.readYamlResources(source);

		Optional<GatewayApiAdmissionResources> admission = admissionResourcesForFirstInstall(bundle, source);
		boolean allCreated = k8sClient.createMissingCrdsAndWait(bundle, source);
		admission.ifPresent(resources -> installAdmissionResources(resources, allCreated));
	}

	private void installAdmissionResources(GatewayApiAdmissionResources resources, boolean allCreated) {
		if (!allCreated) {
			log.info("A Gateway API CRD was created concurrently. Skipping admission protection and continuing deployment.");
			return;
		}
		try {
			if (!k8sClient.createClusterResource(resources.policy())) {
				log.info("Gateway API admission policy already exists. Skipping the binding and continuing deployment.");
				return;
			}
			if (!k8sClient.createClusterResource(resources.binding())) {
				log.info("Gateway API admission binding already exists. Leaving it unchanged and continuing deployment.");
			}
		} catch (IllegalStateException exception) {
			warnOnForbiddenAdmissionAccess(exception);
		}
	}

	private Optional<GatewayApiAdmissionResources> admissionResourcesForFirstInstall(List<HasMetadata> bundle, String source) {
		if (!k8sClient.listCrdsByGroup(GATEWAY_GROUP).isEmpty()) {
			log.info("Existing Gateway API CRDs found. Leaving admission resources unchanged and continuing deployment.");
			return Optional.empty();
		}
		try {
			boolean policyExists = k8sClient.clusterResourceExists(ValidatingAdmissionPolicy.class, GATEWAY_ADMISSION_NAME);
			boolean bindingExists = k8sClient.clusterResourceExists(ValidatingAdmissionPolicyBinding.class, GATEWAY_ADMISSION_NAME);
			if (policyExists || bindingExists) {
				log.info("Existing Gateway API admission resources found. Leaving the pair unchanged and continuing deployment.");
				return Optional.empty();
			}
		} catch (IllegalStateException exception) {
			warnOnForbiddenAdmissionAccess(exception);
			return Optional.empty();
		}
		return Optional.of(GatewayApiAdmissionResources.from(bundle, GATEWAY_ADMISSION_NAME, source));
	}

	private static void warnOnForbiddenAdmissionAccess(IllegalStateException exception) {
		if (!(exception.getCause() instanceof KubernetesClientException apiError)
			|| apiError.getCode() != HttpURLConnection.HTTP_FORBIDDEN) {
			throw exception;
		}
		log.warn("Could not fully install optional Gateway API upgrade protection. Continuing deployment. {} ({})",
			exception.getMessage(), apiError.getMessage());
	}

	String gatewayApiBundleLocation(IngressToolConfig config) {
		if (config.airgapped()) {
			return Path.of(
				config.helm().localHelmChartFolder(),
				config.helm().chart(),
				"charts/traefik/crds/gateway-api-standard-install.yaml"
			).toString();
		}

		return GATEWAY_API_CRD;
	}
}
