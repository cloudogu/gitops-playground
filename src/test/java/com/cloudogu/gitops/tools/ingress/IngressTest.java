package com.cloudogu.gitops.tools.ingress;

import com.cloudogu.gitops.application.context.ContextBuilder;
import com.cloudogu.gitops.application.context.DeploymentContext;
import com.cloudogu.gitops.application.orchestration.GitHandler;
import com.cloudogu.gitops.application.repository.RepositoryWorkspace;
import com.cloudogu.gitops.config.Config;
import com.cloudogu.gitops.infrastructure.deployment.Deployer;
import com.cloudogu.gitops.infrastructure.deployment.DeploymentStrategy.RepoType;
import com.cloudogu.gitops.infrastructure.git.GitRepo;
import com.cloudogu.gitops.infrastructure.git.providers.GitProvider;
import com.cloudogu.gitops.infrastructure.helm.HelmClient;
import com.cloudogu.gitops.infrastructure.kubernetes.api.K8sClient;
import com.cloudogu.gitops.testhelper.git.ScmManagerProviderMock;
import com.cloudogu.gitops.testhelper.git.TestGitRepoFactory;
import com.cloudogu.gitops.tools.common.HelmChartConfig;
import com.cloudogu.gitops.tools.common.ImagePullSecretCreator;
import com.cloudogu.gitops.utils.AirGappedUtils;
import com.cloudogu.gitops.utils.FileSystemUtils;
import tools.jackson.core.type.TypeReference;
import tools.jackson.dataformat.yaml.YAMLMapper;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.mockwebserver.DefaultMockServer;
import io.fabric8.mockwebserver.http.RecordedRequest;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import ch.qos.logback.classic.Level;
import com.cloudogu.gitops.testhelper.TestLogger;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@EnableKubernetesMockClient
class IngressTest {

	private static final TypeReference<Map<String, Object>> YAML_MAP_TYPE = new TypeReference<>() {
	};
	private static final YAMLMapper YAML_MAPPER = YAMLMapper.builder().build();
	private static final String POLICY_NAME = "safe-upgrades.gateway.networking.k8s.io";
	private static final String GROUP = "gateway.networking.k8s.io";
	private static final String CRDS = "/apis/apiextensions.k8s.io/v1/customresourcedefinitions";
	private static final String GATEWAYS = CRDS + "/gateways." + GROUP;
	private static final String POLICIES = "/apis/admissionregistration.k8s.io/v1/validatingadmissionpolicies";
	private static final String BINDINGS = "/apis/admissionregistration.k8s.io/v1/validatingadmissionpolicybindings";
	private static final String POLICY_PATH = POLICIES + "/" + POLICY_NAME;
	private static final String BINDING_PATH = BINDINGS + "/" + POLICY_NAME;
	private static final String POLICY = """
		apiVersion: admissionregistration.k8s.io/v1
		kind: ValidatingAdmissionPolicy
		metadata:
		  name: safe-upgrades.gateway.networking.k8s.io
		spec:
		  matchConstraints:
		    resourceRules:
		    - apiGroups: [apiextensions.k8s.io]
		      apiVersions: [v1]
		      operations: [UPDATE]
		      resources: [customresourcedefinitions]
		  validations:
		  - expression: 'true'
		""";
	private static final String BINDING = """
		apiVersion: admissionregistration.k8s.io/v1
		kind: ValidatingAdmissionPolicyBinding
		metadata:
		  name: safe-upgrades.gateway.networking.k8s.io
		spec:
		  policyName: safe-upgrades.gateway.networking.k8s.io
		  validationActions: [Deny]
		""";

	// setting default config values with ingress active
	private final Config config = new Config();

	@TempDir
	Path tempDir;

	private Path temporaryYamlFile;
	private final FileSystemUtils fileSystemUtils = new FileSystemUtils();
	private File clusterResourcesRepoDir;
	private RepositoryWorkspace repositoryWorkspace;
	private DeploymentContext deploymentContext;

	private final ScmManagerProviderMock scmManagerMock = new ScmManagerProviderMock();

	@Mock
	private Deployer deployer;
	@Mock
	private AirGappedUtils airGappedUtils;
	@Mock
	private GitHandler gitHandler;
	@Mock
	private GitProvider gitProvider;
	@Mock
	private ImagePullSecretCreator imagePullSecretCreator;
	@Mock
	private K8sClient k8sClient;
	@Mock
	private HelmClient helmClient;

	KubernetesClient client;
	KubernetesMockServer server;

	IngressTest() {
		config.getApplication().setNamePrefix("foo-");
		config.getApplication().setSkipCrds(true);
		config.getFeatures().getIngress().setActive(true);
	}

	@Test
	void helmReleaseIsInstalled() throws GitAPIException, IOException {
		install(createIngress());

		/* Assert one default value */
		Map<String, Object> actual = parseActualYaml();
		Map<String, Object> deployment = (Map<String, Object>) actual.get("deployment");
		assertThat(deployment.get("replicaCount")).isEqualTo(2);

		verify(deployer).deployFeature(
			config.getFeatures().getIngress().getHelm().getRepoURL(),
			"traefik",
			config.getFeatures().getIngress().getHelm().getChart(),
			config.getFeatures().getIngress().getHelm().getVersion(),
			"foo-" + config.getFeatures().getIngress().getIngressNamespace(),
			"traefik",
			temporaryYamlFile,
			RepoType.HELM,
			false,
			deploymentContext,
			repositoryWorkspace
		);

		Map<String, Object> actualDeployment = (Map<String, Object>) parseActualYaml().get("deployment");
		assertThat(actualDeployment.get("metrics")).isNull();
		assertThat(actualDeployment.get("networkPolicy")).isNull();
		assertThat(parseActualYaml()).doesNotContainKey("imagePullSecrets");
	}

	@Test
	void preparesTraefikAppContentInClusterResourcesWorkspaceWithoutCopyingTemplates() throws GitAPIException {
		install(createIngress());

		assertThat(new File(clusterResourcesRepoDir, "apps/traefik")).exists();
		assertThat(new File(clusterResourcesRepoDir, "apps/traefik/templates")).doesNotExist();
	}

	@Test
	void setsPodResourceLimitsAndRequests() throws GitAPIException, IOException {
		config.getApplication().setPodResources(true);

		install(createIngress());

		Map<String, Object> deployment = (Map<String, Object>) parseActualYaml().get("deployment");
		assertThat((Map<String, Object>) deployment.get("resources")).containsKeys("limits", "requests");
	}

	@Test
	void whenIngressIsNotEnabledIngressHelmValuesYamlHasNoContent() throws GitAPIException {
		config.getFeatures().getIngress().setActive(false);

		assertFalse(createIngress().isEnabled(new ContextBuilder(config).build()));
	}

	@Test
	void additionalHelmValuesMergedWithDefaultValues() throws GitAPIException, IOException {
		Map<String, Object> controllerValues = new LinkedHashMap<>();
		controllerValues.put("replicaCount", 42);
		controllerValues.put("span", "7,5");
		Map<String, Object> values = new LinkedHashMap<>();
		values.put("controller", controllerValues);
		config.getFeatures().getIngress().getHelm().setValues(values);

		install(createIngress());
		Map<String, Object> actual = parseActualYaml();
		Map<String, Object> controller = (Map<String, Object>) actual.get("controller");

		assertThat(controller.get("replicaCount")).isEqualTo(42);
		assertThat(controller.get("span")).isEqualTo("7,5");
	}

	@Test
	void helmReleaseIsInstalledInAirGappedMode() throws GitAPIException, IOException {
		when(gitHandler.getResourcesScm()).thenReturn(gitProvider);
		when(gitProvider.repoUrl(any())).thenReturn("http://scmm.foo-scm-manager.svc.cluster.local/scm/repo/a/b");
		when(airGappedUtils.mirrorHelmRepoToGit(any(HelmChartConfig.class))).thenReturn("a/b");

		config.getApplication().setMirrorRepos(true);

		Path rootChartsFolder = Files.createTempDirectory(getClass().getSimpleName());
		config.getApplication().setLocalHelmChartFolder(rootChartsFolder.toString());

		Path sourceChart = rootChartsFolder.resolve("traefik");
		Files.createDirectories(sourceChart);

		Map<String, Object> chartYaml = Map.of("version", "1.2.3");
		fileSystemUtils.writeYaml(chartYaml, sourceChart.resolve("Chart.yaml").toFile());

		install(createIngress());

		ArgumentCaptor<HelmChartConfig> helmConfig = ArgumentCaptor.forClass(HelmChartConfig.class);
		verify(airGappedUtils).mirrorHelmRepoToGit(helmConfig.capture());
		assertThat(helmConfig.getValue().chart()).isEqualTo("traefik");
		assertThat(helmConfig.getValue().repoURL()).isEqualTo("https://traefik.github.io/charts");
		assertThat(helmConfig.getValue().version()).isEqualTo("42.4.1");

		verify(deployer).deployFeature(
			"http://scmm.foo-scm-manager.svc.cluster.local/scm/repo/a/b",
			"traefik",
			".",
			"1.2.3",
			"foo-" + config.getFeatures().getIngress().getIngressNamespace(),
			"traefik",
			temporaryYamlFile,
			RepoType.GIT,
			false,
			deploymentContext,
			repositoryWorkspace
		);
	}

	@Test
	void whenMonitoringIsEnabledMetricsAreEnabled() throws GitAPIException, IOException {
		config.getFeatures().getMonitoring().setActive(true);
		config.getApplication().setNamePrefix("heliosphere");

		install(createIngress());

		Map<String, Object> actual = parseActualYaml();
		Map<String, Object> metrics = (Map<String, Object>) actual.get("metrics");
		Map<String, Object> prometheus = (Map<String, Object>) metrics.get("prometheus");
		Map<String, Object> serviceMonitor = (Map<String, Object>) prometheus.get("serviceMonitor");

		assertThat(metrics.get("enabled")).isEqualTo(true);
		assertThat(serviceMonitor.get("enabled")).isEqualTo(true);
		assertThat(serviceMonitor.get("namespace")).isEqualTo("heliospheremonitoring");
	}

	@Test
	void createsLeastPrivilegeNetworkPolicy() throws GitAPIException, IOException {
		config.getApplication().setNetpols(true);
		config.getFeatures().getMonitoring().setActive(true);
		config.getFeatures().getMonitoring().setNamespace("observability");

		install(createIngress());

		File networkPolicy = new File(
			clusterResourcesRepoDir,
			"apps/traefik/netpols/allow-required-access-to-traefik.yaml"
		);
		assertThat(networkPolicy).exists();
		assertThat(Files.readString(networkPolicy.toPath()))
			.contains("namespace: foo-ingress")
			.contains("app.kubernetes.io/name: traefik")
			.contains("port: web")
			.contains("port: websecure")
			.contains("kubernetes.io/metadata.name: foo-observability")
			.contains("prometheus: kube-prometheus-stack-prometheus")
			.contains("port: metrics");
	}

	@Test
	void removesNetworkPolicyWhenNetworkPoliciesAreDisabled() throws GitAPIException, IOException {
		Ingress ingress = createIngress();
		Path networkPolicy = Path.of(
			clusterResourcesRepoDir.getAbsolutePath(),
			"apps/traefik/netpols/allow-required-access-to-traefik.yaml"
		);
		Files.createDirectories(networkPolicy.getParent());
		Files.writeString(networkPolicy, "stale");

		install(ingress);

		assertThat(networkPolicy).doesNotExist();
	}

	@Test
	void deploysImagePullSecretsForProxyRegistry() throws GitAPIException, IOException {
		config.getRegistry().setCreateImagePullSecrets(true);
		config.getRegistry().setProxyUrl("proxy-url");
		config.getRegistry().setProxyUsername("proxy-user");
		config.getRegistry().setProxyPassword("proxy-pw");

		install(createIngress());

		Map<String, Object> deployment = (Map<String, Object>) parseActualYaml().get("deployment");
		assertThat(deployment.get("imagePullSecrets")).isEqualTo(List.of(Map.of("name", "proxy-registry")));
	}

	@Test
	void allowsOverridingTheImage() throws GitAPIException, IOException {
		config.getFeatures().getIngress().getHelm().setImage("localhost/abc:v42");

		install(createIngress());

		Map<String, Object> yaml = parseActualYaml();
		Map<String, Object> image = (Map<String, Object>) yaml.get("image");
		assertThat(image.get("repository")).isEqualTo("localhost/abc");
		assertThat(image.get("tag")).isEqualTo("v42");
		assertThat(image.get("digest")).isNull();
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void createsTheAdmissionPairAfterAllCrdsAreEstablishedFromOneBundle(boolean airgapped) throws Exception {
		// Given
		config.getApplication().setSkipCrds(false);
		String bundle = String.join("---\n", BINDING, crdManifest("gateways"), POLICY);
		DefaultMockServer downloads = new DefaultMockServer(false);
		Ingress ingress = bootstrapIngress();
		if (airgapped) {
			writeAirgapBundle(bundle);
		} else {
			IngressToolConfig settings = new IngressToolConfigMapper(config).map(new ContextBuilder(config).build());
			assertThat(ingress.gatewayApiBundleLocation(settings)).isEqualTo(
				"https://github.com/kubernetes-sigs/gateway-api/releases/download/v1.6.1/standard-install.yaml");
			downloads.expect().get().withPath("/gateway.yaml").andReturn(200, bundle).once();
			downloads.start();
			doReturn(downloads.url("/gateway.yaml")).when(ingress).gatewayApiBundleLocation(any());
		}
		expectList(List.of(crd("widgets", "example.com", "v1")));
		expectAdmissionState(false, false);
		expectNewCrd("gateways");
		expectAdmissionCreate(POLICIES, POLICY, 201);
		expectAdmissionCreate(BINDINGS, BINDING, 201);

		// When
		try {
			ingress.bootstrapCrds(new ContextBuilder(config).build());
		} finally {
			if (!airgapped) {
				downloads.shutdown();
			}
		}

		// Then
		if (!airgapped) {
			assertThat(downloads.getRequestCount()).isOne();
		}
		assertRequests("GET " + CRDS, "GET " + POLICY_PATH, "GET " + BINDING_PATH, "GET " + GATEWAYS,
			"POST " + CRDS, "GET " + GATEWAYS, "POST " + POLICIES, "POST " + BINDINGS);
	}

	@Test
	void repeatedBootstrapReadsEstablishedCrdsAndLeavesAdmissionResourcesAlone() throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		DeploymentContext context = new ContextBuilder(config).build();
		expectList(List.of());
		expectAdmissionState(false, false);
		expectNewCrd("gateways");
		expectAdmissionCreate(POLICIES, POLICY, 201);
		expectAdmissionCreate(BINDINGS, BINDING, 201);
		ingress.bootstrapCrds(context);
		Map<String, Object> existing = crd("gateways", GROUP, "v1.6.1");
		expectList(List.of(existing));
		server.expect().get().withPath(GATEWAYS).andReturn(200, existing).times(2);

		// When
		ingress.bootstrapCrds(context);

		// Then
		assertRequests("GET " + CRDS, "GET " + POLICY_PATH, "GET " + BINDING_PATH, "GET " + GATEWAYS,
			"POST " + CRDS, "GET " + GATEWAYS, "POST " + POLICIES, "POST " + BINDINGS,
			"GET " + CRDS, "GET " + GATEWAYS, "GET " + GATEWAYS);
	}

	@ParameterizedTest
	@CsvSource({"gateways,v1.4.0", "gateways,v1.6.1", "tcproutes,v1.6.1"})
	void completesAnExistingInstallationWithoutTouchingAdmissionAndDeploysTraefik(String plural, String version)
		throws Exception {
		// Given
		config.getApplication().setSkipCrds(false);
		config.getFeatures().getArgocd().setActive(true);
		config.getFeatures().getArgocd().setOperator(true);
		Path bundle = Files.writeString(tempDir.resolve("gateway.yaml"), crdManifest("gateways") + "---\n" + crdManifest("httproutes"));
		Ingress ingress = bootstrapIngress();
		doReturn(bundle.toString()).when(ingress).gatewayApiBundleLocation(any());
		expectList(List.of(crd(plural, GROUP, version)));
		boolean existingGateway = plural.equals("gateways");
		if (existingGateway) {
			server.expect().get().withPath(GATEWAYS).andReturn(200, crd(plural, GROUP, version)).times(2);
		} else {
			expectNewCrd("gateways");
		}
		expectNewCrd("httproutes");
		when(helmClient.template(eq("traefik"), anyString(), any())).thenReturn("kind: ClusterRole\n");
		doReturn("applied").when(k8sClient).applyYaml(anyString());

		// When
		ingress.bootstrapCrds(new ContextBuilder(config).build());
		install(ingress);

		// Then
		List<String> expected = new ArrayList<>(List.of("GET " + CRDS, "GET " + GATEWAYS));
		if (!existingGateway) {
			expected.add("POST " + CRDS);
		}
		String routes = CRDS + "/httproutes." + GROUP;
		expected.addAll(List.of("GET " + GATEWAYS, "GET " + routes, "POST " + CRDS, "GET " + routes));
		assertRequests(expected.toArray(String[]::new));
		ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
		verify(k8sClient).applyYaml(path.capture());
		assertThat(Files.readString(Path.of(path.getValue())).trim()).isEqualTo("kind: ClusterRole");
		verify(deployer).deployFeature(any(), any(), any(), any(), any(), any(), any(), any(), eq(false), any(), any());
	}

	@ParameterizedTest
	@CsvSource({"true,false", "false,true", "true,true"})
	void leavesExistingAdmissionResourcesAndAnyMissingPartnerAlone(boolean policyExists, boolean bindingExists)
		throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(crdManifest("gateways"));
		expectList(List.of());
		expectAdmissionState(policyExists, bindingExists);
		expectNewCrd("gateways");

		// When
		ingress.bootstrapCrds(new ContextBuilder(config).build());

		// Then
		assertRequests("GET " + CRDS, "GET " + POLICY_PATH, "GET " + BINDING_PATH,
			"GET " + GATEWAYS, "POST " + CRDS, "GET " + GATEWAYS);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void skipsAdmissionWhenAnotherClientCreatesABundleCrd(boolean createConflict) throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		expectList(List.of());
		expectAdmissionState(false, false);
		if (createConflict) {
			expectMissing(GATEWAYS);
			server.expect().post().withPath(CRDS).andReturn(409, status(409, "AlreadyExists")).once();
		}
		server.expect().get().withPath(GATEWAYS).andReturn(200, crd("gateways", GROUP, "v1.6.1")).times(2);

		// When
		ingress.bootstrapCrds(new ContextBuilder(config).build());

		// Then
		List<String> expected = new ArrayList<>(List.of("GET " + CRDS, "GET " + POLICY_PATH, "GET " + BINDING_PATH));
		if (createConflict) {
			expected.addAll(List.of("GET " + GATEWAYS, "POST " + CRDS));
		}
		expected.addAll(List.of("GET " + GATEWAYS, "GET " + GATEWAYS));
		assertRequests(expected.toArray(String[]::new));
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void preservesConcurrentlyCreatedAdmissionResources(boolean policyConflict) throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		expectList(List.of());
		expectAdmissionState(false, false);
		expectNewCrd("gateways");
		expectAdmissionCreate(POLICIES, POLICY, policyConflict ? 409 : 201);
		if (!policyConflict) {
			expectAdmissionCreate(BINDINGS, BINDING, 409);
		}

		// When
		ingress.bootstrapCrds(new ContextBuilder(config).build());

		// Then
		List<String> expected = new ArrayList<>(List.of("GET " + CRDS, "GET " + POLICY_PATH, "GET " + BINDING_PATH,
			"GET " + GATEWAYS, "POST " + CRDS, "GET " + GATEWAYS, "POST " + POLICIES));
		if (!policyConflict) {
			expected.add("POST " + BINDINGS);
		}
		assertRequests(expected.toArray(String[]::new));
	}

	@ParameterizedTest
	@ValueSource(strings = {"missing policy", "missing binding", "duplicate policy", "wrong policy reference", "missing spec"})
	void rejectsAnInvalidAdmissionPairBeforeCreatingAnything(String defect) throws Exception {
		// Given
		String resources = switch (defect) {
			case "missing policy" -> BINDING;
			case "missing binding" -> POLICY;
			case "duplicate policy" -> String.join("---\n", POLICY, BINDING, POLICY);
			case "wrong policy reference" -> POLICY + "---\n" + BINDING.replace("policyName: safe-upgrades", "policyName: other");
			default -> POLICY.substring(0, POLICY.indexOf("spec:")) + "---\n" + BINDING;
		};
		Ingress ingress = airgapBootstrap(crdManifest("gateways") + "---\n" + resources);
		expectList(List.of());
		expectAdmissionState(false, false);

		DeploymentContext context = new ContextBuilder(config).build();

		// When / Then
		assertThatThrownBy(() -> ingress.bootstrapCrds(context))
			.isInstanceOf(IllegalArgumentException.class).hasMessageContaining(POLICY_NAME);
		assertRequests("GET " + CRDS, "GET " + POLICY_PATH, "GET " + BINDING_PATH);
	}

	@Test
	void stopsBeforeListingCrdsWhenTheBundleCannotBeParsed() throws Exception {
		// Given
		Ingress ingress = airgapBootstrap("metadata: [unterminated");

		DeploymentContext context = new ContextBuilder(config).build();

		// When / Then
		assertThatThrownBy(() -> ingress.bootstrapCrds(context))
			.hasMessageContaining("gateway-api-standard-install.yaml");
		assertThat(server.getRequestCount()).isZero();
	}

	@Test
	void doesNotCreateAdmissionProtectionWhenTheEstablishedCheckFails() throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		expectList(List.of());
		expectAdmissionState(false, false);
		expectMissing(GATEWAYS);
		server.expect().post().withPath(CRDS).andReturn(201, crd("gateways", GROUP, "v1.6.1")).once();
		server.expect().get().withPath(GATEWAYS).andReturn(403, status(403, "Forbidden")).once();

		DeploymentContext context = new ContextBuilder(config).build();

		// When / Then
		assertThatThrownBy(() -> ingress.bootstrapCrds(context))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("Established");
		assertRequests("GET " + CRDS, "GET " + POLICY_PATH, "GET " + BINDING_PATH, "GET " + GATEWAYS,
			"POST " + CRDS, "GET " + GATEWAYS);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void bootstrapsCrdsAfterForbiddenAdmissionGet(boolean binding) throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		TestLogger logger = new TestLogger(Ingress.class);
		expectList(List.of());
		List<String> expected = new ArrayList<>(List.of("GET " + CRDS, "GET " + POLICY_PATH));
		if (binding) {
			expectMissing(POLICY_PATH);
			expected.add("GET " + BINDING_PATH);
		}
		server.expect().get().withPath(binding ? BINDING_PATH : POLICY_PATH)
			.andReturn(403, status(403, "Forbidden")).once();
		expectNewCrd("gateways");
		expected.addAll(List.of("GET " + GATEWAYS, "POST " + CRDS, "GET " + GATEWAYS));

		// When
		ingress.bootstrapCrds(new ContextBuilder(config).build());

		// Then
		assertRequests(expected.toArray(String[]::new));
		assertAdmissionWarning(logger, "get", binding);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void continuesAfterForbiddenAdmissionCreate(boolean binding) throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		TestLogger logger = new TestLogger(Ingress.class);
		expectList(List.of());
		expectAdmissionState(false, false);
		expectNewCrd("gateways");
		List<String> expected = new ArrayList<>(List.of("GET " + CRDS, "GET " + POLICY_PATH, "GET " + BINDING_PATH,
			"GET " + GATEWAYS, "POST " + CRDS, "GET " + GATEWAYS, "POST " + POLICIES));
		if (binding) {
			expectAdmissionCreate(POLICIES, POLICY, 201);
			expected.add("POST " + BINDINGS);
		}
		server.expect().post().withPath(binding ? BINDINGS : POLICIES).andReturn(403, status(403, "Forbidden")).once();

		// When
		ingress.bootstrapCrds(new ContextBuilder(config).build());

		// Then
		assertRequests(expected.toArray(String[]::new));
		assertAdmissionWarning(logger, "create", binding);
	}

	private static void assertAdmissionWarning(TestLogger logger, String operation, boolean binding) {
		String kind = binding ? "ValidatingAdmissionPolicyBinding" : "ValidatingAdmissionPolicy";
		assertThat(logger.getLogs().search("Continuing deployment", Level.WARN)).singleElement()
			.satisfies(event -> assertThat(event.getFormattedMessage())
				.contains("Forbidden", operation + " " + kind + " " + POLICY_NAME));
	}

	@Test
	void stopsBeforeCreatingCrdsWhenTheAdmissionLookupFails() throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		expectList(List.of());
		server.expect().get().withPath(POLICY_PATH).andReturn(401, status(401, "Unauthorized")).once();

		DeploymentContext context = new ContextBuilder(config).build();

		// When / Then
		assertThatThrownBy(() -> ingress.bootstrapCrds(context))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining(POLICY_NAME);
		assertRequests("GET " + CRDS, "GET " + POLICY_PATH);
	}

	@ParameterizedTest
	@ValueSource(strings = {"{}", "", "null"})
	void rejectsAnIncompleteAdmissionLookupInsteadOfTreatingItAsAbsent(String response) throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		expectList(List.of());
		server.expect().get().withPath(POLICY_PATH).andReturn(200, response).once();

		DeploymentContext context = new ContextBuilder(config).build();

		// When / Then
		assertThatThrownBy(() -> ingress.bootstrapCrds(context))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining(POLICY_NAME);
		assertRequests("GET " + CRDS, "GET " + POLICY_PATH);
	}

	@Test
	void stopsOnAdmissionCreateErrorWithoutCreatingTheBinding() throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		expectList(List.of());
		expectAdmissionState(false, false);
		expectNewCrd("gateways");
		server.expect().post().withPath(POLICIES).andReturn(422, status(422, "Invalid")).once();

		DeploymentContext context = new ContextBuilder(config).build();

		// When / Then
		assertThatThrownBy(() -> ingress.bootstrapCrds(context))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining(POLICY_NAME);
		assertRequests("GET " + CRDS, "GET " + POLICY_PATH, "GET " + BINDING_PATH,
			"GET " + GATEWAYS, "POST " + CRDS, "GET " + GATEWAYS, "POST " + POLICIES);
	}

	@Test
	void stopsOnListFailureBeforeAnyOtherClusterRequest() throws Exception {
		// Given
		Ingress ingress = airgapBootstrap(bundle());
		server.expect().get().withPath(CRDS).andReturn(403, status(403, "Forbidden")).once();

		DeploymentContext context = new ContextBuilder(config).build();

		// When / Then
		assertThatThrownBy(() -> ingress.bootstrapCrds(context))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining(GROUP);
		assertRequests("GET " + CRDS);
	}

	@ParameterizedTest
	@CsvSource({"false,false", "true,true"})
	void skipsTheEntireGatewayBootstrapWhenDisabledOrSkipped(boolean active, boolean skipCrds) throws Exception {
		// Given
		config.getFeatures().getIngress().setActive(active);
		config.getApplication().setSkipCrds(skipCrds);
		Ingress ingress = spy(createIngress());

		// When / Then
		ingress.bootstrapCrds(new ContextBuilder(config).build());
		verify(ingress, never()).gatewayApiBundleLocation(any());
		verifyNoInteractions(k8sClient);
	}

	@Test
	void doesNotReadGatewayBundleWhenIngressIsDisabled() throws Exception {
		// Given
		config.getApplication().setSkipCrds(false);
		config.getFeatures().getIngress().setActive(false);
		Ingress ingress = spy(createIngress());

		// When
		install(ingress);

		// Then
		verify(ingress, never()).gatewayApiBundleLocation(any());
		verifyNoInteractions(k8sClient);
	}

	@Test
	void appliesClusterRbacInOperatorMode() throws Exception {
		config.getFeatures().getArgocd().setActive(true);
		config.getFeatures().getArgocd().setOperator(true);
		when(helmClient.template(eq("traefik"), eq("traefik/traefik"), any())).thenReturn("""
			---
			kind: ClusterRole
			metadata:
			  name: traefik-ingress
			---
			kind: ClusterRoleBinding
			metadata:
			  name: traefik-ingress
			roleRef:
			  kind: ClusterRole
			---
			kind: Deployment
			metadata:
			  name: traefik
			""");

		install(createIngress());

		ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
		verify(k8sClient).applyYaml(path.capture());
		assertThat(Files.readString(Path.of(path.getValue())))
			.contains("kind: ClusterRole\n")
			.contains("kind: ClusterRoleBinding")
			.doesNotContain("kind: Deployment");
	}

	@Test
	void skipsGatewayBundleAndClusterRbacWhenCrdsAreSkippedOutsideOperatorMode() throws Exception {
		Ingress ingress = spy(createIngress());
		install(ingress);

		verify(ingress, never()).gatewayApiBundleLocation(any());
		verify(helmClient, never()).template(anyString(), anyString(), any());
		verify(k8sClient, never()).applyYaml(anyString());
		verify(k8sClient, never()).listCrdsByGroup(anyString());
	}

	@Test
	void getNamespaceFromFeature() throws GitAPIException {
		assertThat(createIngress().getActiveNamespaceFromFeature(new ContextBuilder(config).build()))
			.isEqualTo("foo-" + config.getFeatures().getIngress().getIngressNamespace());

		config.getFeatures().getIngress().setActive(false);

		assertThat(createIngress().getActiveNamespaceFromFeature(new ContextBuilder(config).build())).isEqualTo(null);
	}

	private Ingress createIngress() throws GitAPIException {
		// We use the real FileSystemUtils and not a mock to make sure file editing works as expected
		FileSystemUtils testFileSystemUtils = new FileSystemUtils() {
			@Override
			public Path writeTempFile(Map<String, Object> mergeMap) {
				Path ret = super.writeTempFile(mergeMap);
				temporaryYamlFile = Path.of(ret.toString().replace(".ftl", ""));
				// Path after template invocation
				return ret;
			}
		};

		TestGitRepoFactory repoProvider = new TestGitRepoFactory(config, testFileSystemUtils) {
			@Override
			public GitRepo create(String repoTarget, GitProvider gitProvider) {
				GitRepo repo = super.create(repoTarget, gitProvider);
				clusterResourcesRepoDir = new File(repo.getAbsoluteLocalRepoTmpDir());
				return repo;
			}
		};

		GitRepo clusterResourcesRepo = repoProvider.create("argocd/cluster-resources", scmManagerMock);

		repositoryWorkspace = spy(new RepositoryWorkspace(clusterResourcesRepo));
		doNothing().when(repositoryWorkspace).commitAndPushClusterResourcesChanges(anyString());

		return new Ingress(
			testFileSystemUtils,
			deployer,
			airGappedUtils,
			gitHandler,
			imagePullSecretCreator,
			new IngressToolConfigMapper(config), k8sClient, helmClient
		);
	}

	private Path writeAirgapBundle(String bundle) throws IOException {
		config.getApplication().setMirrorRepos(true);
		config.getApplication().setLocalHelmChartFolder(tempDir.toString());
		Path chart = Files.createDirectories(tempDir.resolve("traefik"));
		Files.writeString(chart.resolve("Chart.yaml"), "version: 1.2.3\n");
		Path bundleDir = Files.createDirectories(chart.resolve("charts/traefik/crds"));
		return Files.writeString(bundleDir.resolve("gateway-api-standard-install.yaml"), bundle);
	}

	private Ingress bootstrapIngress() throws GitAPIException {
		k8sClient = spy(new K8sClient());
		k8sClient.setClient(client);
		return spy(createIngress());
	}

	private Ingress airgapBootstrap(String bundle) throws Exception {
		config.getApplication().setSkipCrds(false);
		writeAirgapBundle(bundle);
		return bootstrapIngress();
	}

	private static String bundle() {
		return String.join("---\n", POLICY, crdManifest("gateways"), BINDING);
	}

	private static String crdManifest(String plural) {
		return """
			apiVersion: apiextensions.k8s.io/v1
			kind: CustomResourceDefinition
			metadata:
			  name: %s.%s
			spec:
			  group: %s
			  names:
			    plural: %s
			""".formatted(plural, GROUP, GROUP, plural);
	}

	private static Map<String, Object> crd(String plural, String group, String version) {
		return Map.of("apiVersion", "apiextensions.k8s.io/v1", "kind", "CustomResourceDefinition",
			"metadata", Map.of("name", plural + "." + group, "annotations", Map.of(GROUP + "/bundle-version", version)),
			"spec", Map.of("group", group),
			"status", Map.of("conditions", List.of(Map.of("type", "Established", "status", "True"))));
	}

	private void expectList(List<?> items) {
		server.expect().get().withPath(CRDS).andReturn(200, Map.of(
			"apiVersion", "apiextensions.k8s.io/v1", "kind", "CustomResourceDefinitionList",
			"metadata", Map.of("resourceVersion", "1"), "items", items)).once();
	}

	private void expectAdmissionState(boolean policyExists, boolean bindingExists) {
		expectAdmissionGet(POLICY_PATH, POLICY, policyExists);
		expectAdmissionGet(BINDING_PATH, BINDING, bindingExists);
	}

	private void expectAdmissionGet(String path, String manifest, boolean exists) {
		if (exists) {
			server.expect().get().withPath(path).andReturn(200, YAML_MAPPER.readTree(manifest).toString()).once();
		} else {
			expectMissing(path);
		}
	}

	private void expectMissing(String path) {
		server.expect().get().withPath(path).andReturn(404, status(404, "NotFound")).once();
	}

	private void expectNewCrd(String plural) {
		String path = CRDS + "/" + plural + "." + GROUP;
		Map<String, Object> created = crd(plural, GROUP, "v1.6.1");
		expectMissing(path);
		server.expect().post().withPath(CRDS).andReturn(201, created).once();
		server.expect().get().withPath(path).andReturn(200, created).once();
	}

	private void expectAdmissionCreate(String collection, String manifest, int code) {
		Object response = code == 409 ? status(code, "AlreadyExists") : YAML_MAPPER.readTree(manifest).toString();
		server.expect().post().withPath(collection).andReturn(code, response).once();
	}

	private static Map<String, Object> status(int code, String reason) {
		return Map.of("apiVersion", "v1", "kind", "Status", "status", "Failure", "code", code, "reason", reason);
	}

	private void assertRequests(String... expected) throws InterruptedException {
		assertThat(server.getRequestCount()).isEqualTo(expected.length);
		for (String operation : expected) {
			RecordedRequest request = server.takeRequest();
			assertThat(request.getMethod() + " " + request.getPath()).isEqualTo(operation);
			if (operation.equals("POST " + POLICIES) || operation.equals("POST " + BINDINGS)) {
				String manifest = operation.equals("POST " + POLICIES) ? POLICY : BINDING;
				assertThat(YAML_MAPPER.readTree(request.getUtf8Body())).isEqualTo(YAML_MAPPER.readTree(manifest));
			}
		}
	}

	private boolean install(Ingress ingress) {
		deploymentContext = new ContextBuilder(config).build();
		return ingress.execute(deploymentContext, repositoryWorkspace);
	}

	private Map<String, Object> parseActualYaml() throws IOException {
		return YAML_MAPPER.readValue(temporaryYamlFile.toFile(), YAML_MAP_TYPE);
	}
}
