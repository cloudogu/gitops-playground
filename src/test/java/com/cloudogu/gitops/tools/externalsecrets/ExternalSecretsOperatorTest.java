package com.cloudogu.gitops.tools.externalsecrets;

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
import com.cloudogu.gitops.utils.CommandExecutorForTest;
import com.cloudogu.gitops.utils.FileSystemUtils;
import tools.jackson.core.type.TypeReference;
import tools.jackson.dataformat.yaml.YAMLMapper;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@EnableKubernetesMockClient(crud = true)
class ExternalSecretsOperatorTest {

	private static final TypeReference<Map<String, Object>> YAML_MAP_TYPE = new TypeReference<>() {
	};
	private static final YAMLMapper YAML_MAPPER = YAMLMapper.builder().build();

	private final Config config = Config.fromMap(Map.of(
		"application", Map.of("namePrefix", "foo-"),
		"registry", Map.of(),
		"features", Map.of(
			"secrets", Map.of("externalSecrets", Map.of("active", true))
		)
	));

	private final CommandExecutorForTest commandExecutor = new CommandExecutorForTest();
	private final FileSystemUtils fileSystemUtils = new FileSystemUtils();
	private Path temporaryYamlFile;
	private File clusterResourcesRepoDir;
	private RepositoryWorkspace repositoryWorkspace;
	private DeploymentContext deploymentContext;

	private final ScmManagerProviderMock scmManagerMock = new ScmManagerProviderMock();

	@Mock
	private Deployer deployer;
	@Mock
	private K8sClient k8sClient;
	@Mock
	private HelmClient helmClient;
	@Mock
	private AirGappedUtils airGappedUtils;
	@Mock
	private GitHandler gitHandler;
	@Mock
	private GitProvider gitProvider;
	@Mock
	private ImagePullSecretCreator imagePullSecretCreator;

	KubernetesClient client;

	@Test
	void isDisabledViaActiveFlag() throws GitAPIException {
		config.getFeatures().getSecrets().getExternalSecrets().setActive(false);

		assertFalse(createExternalSecretsOperator().isEnabled(new ContextBuilder(config).build()));
	}

	@Test
	void helmReleaseIsInstalled() throws GitAPIException, IOException {
		install(createExternalSecretsOperator());

		verify(deployer).deployFeature(
			"https://charts.external-secrets.io",
			"external-secrets",
			"external-secrets",
			"2.14.0",
			"foo-secrets",
			"external-secrets",
			temporaryYamlFile,
			RepoType.HELM,
			false,
			deploymentContext,
			repositoryWorkspace
		);

		assertThat(parseActualYaml()).doesNotContainKeys("resources");
		assertThat(parseActualYaml()).doesNotContainKey("imagePullSecrets");
		assertThat(parseActualYaml()).doesNotContainKey("certController");
		assertThat(parseActualYaml()).doesNotContainKey("webhook");

		assertThat(parseActualYaml().get("installCRDs")).isNull();
	}

	@Test
	void bootstrapsOnlyExternalSecretsCrdsBeforeToolDeployment() throws Exception {
		config.getFeatures().getArgocd().setActive(true);
		config.getFeatures().getArgocd().setOperator(true);
		when(helmClient.template(eq("external-secrets"), eq("external-secrets/external-secrets"), any()))
			.thenReturn(renderedClusterScopedResources());
		ExternalSecretsOperator operator = createExternalSecretsOperator();
		DeploymentContext context = new ContextBuilder(config).build();

		operator.bootstrapCrds(context);

		ArgumentCaptor<Map<String, ?>> helmArgsCaptor = ArgumentCaptor.forClass(Map.class);
		verify(helmClient).template(
			eq("external-secrets"),
			eq("external-secrets/external-secrets"),
			helmArgsCaptor.capture()
		);
		Map<String, Object> bootstrapValues = YAML_MAPPER.readValue(
			Path.of(helmArgsCaptor.getValue().get("values").toString()).toFile(),
			YAML_MAP_TYPE
		);
		assertThat(bootstrapValues.get("installCRDs")).isEqualTo(true);

		ArgumentCaptor<String> pathCaptor = ArgumentCaptor.forClass(String.class);
		verify(k8sClient).createMissingCrdsAndWait(pathCaptor.capture());
		verify(k8sClient, never()).applyYaml(anyString());
		String appliedYaml = Files.readString(Path.of(pathCaptor.getValue()));
		assertThat(appliedYaml)
			.contains("kind: CustomResourceDefinition")
			.doesNotContain("kind: ClusterRole")
			.doesNotContain("kind: ValidatingWebhookConfiguration");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: example\n"})
	void failsBootstrapWhenRenderedChartContainsNoCrds(String renderedManifests) throws GitAPIException {
		// Given
		config.getApplication().setSkipCrds(false);
		when(helmClient.template(eq("external-secrets"), eq("external-secrets/external-secrets"), any()))
			.thenReturn(renderedManifests);
		ExternalSecretsOperator operator = createExternalSecretsOperator();
		DeploymentContext context = new ContextBuilder(config).build();

		// When / Then
		assertThatThrownBy(() -> operator.bootstrapCrds(context))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("No CRDs found")
			.hasMessageContaining("external-secrets");
		verify(helmClient).template(eq("external-secrets"), eq("external-secrets/external-secrets"), any());
		verifyNoInteractions(k8sClient);
	}

	@Test
	void bootstrapsExternalSecretsCrdsFromLocalChartInAirGappedMode() throws Exception {
		config.getApplication().setMirrorRepos(true);
		Path localHelmCharts = Files.createTempDirectory(getClass().getSimpleName());
		config.getApplication().setLocalHelmChartFolder(localHelmCharts.toString());
		String localChart = localHelmCharts.resolve("external-secrets").toString();
		when(helmClient.template(eq("external-secrets"), eq(localChart), any()))
			.thenReturn(renderedClusterScopedResources());
		ExternalSecretsOperator operator = createExternalSecretsOperator();
		DeploymentContext context = new ContextBuilder(config).build();

		operator.bootstrapCrds(context);

		verify(helmClient, never()).addRepo(anyString(), anyString());
		verify(k8sClient).createMissingCrdsAndWait(anyString());
	}

	@Test
	void doesNotBootstrapExternalSecretsCrdsWhenCrdsAreSkipped() throws Exception {
		config.getApplication().setSkipCrds(true);
		ExternalSecretsOperator operator = createExternalSecretsOperator();
		DeploymentContext context = new ContextBuilder(config).build();

		operator.bootstrapCrds(context);

		verify(helmClient, never()).template(anyString(), anyString(), any());
		verify(k8sClient, never()).createMissingCrdsAndWait(anyString());
	}

	@Test
	void doesNotBootstrapExternalSecretsCrdsWhenExternalSecretsIsDisabled() throws GitAPIException {
		// Given
		config.getFeatures().getSecrets().getExternalSecrets().setActive(false);
		ExternalSecretsOperator operator = createExternalSecretsOperator();
		DeploymentContext context = new ContextBuilder(config).build();

		// When
		operator.bootstrapCrds(context);

		// Then
		verify(helmClient, never()).template(anyString(), anyString(), any());
		verify(k8sClient, never()).createMissingCrdsAndWait(anyString());
	}

	@Test
	void operatorDeploymentAppliesClusterScopedResourcesWithoutCrds() throws Exception {
		config.getFeatures().getArgocd().setActive(true);
		config.getFeatures().getArgocd().setOperator(true);
		when(helmClient.template(eq("external-secrets"), eq("external-secrets/external-secrets"), any()))
			.thenReturn(renderedClusterScopedResources());

		install(createExternalSecretsOperator());

		ArgumentCaptor<String> pathCaptor = ArgumentCaptor.forClass(String.class);
		verify(k8sClient).applyYaml(pathCaptor.capture());
		verify(k8sClient, never()).createMissingCrdsAndWait(anyString());
		String appliedYaml = Files.readString(Path.of(pathCaptor.getValue()));
		assertThat(appliedYaml)
			.contains("kind: ClusterRole")
			.contains("kind: ValidatingWebhookConfiguration")
			.doesNotContain("kind: CustomResourceDefinition");
		assertThat(parseActualYaml().get("installCRDs")).isEqualTo(false);
	}

	@Test
	void preparesExternalSecretsAppContentInClusterResourcesWorkspaceWithoutCopyingTemplates() throws GitAPIException {
		install(createExternalSecretsOperator());

		assertThat(new File(clusterResourcesRepoDir, "apps/external-secrets")).exists();
		assertThat(new File(clusterResourcesRepoDir, "apps/external-secrets/templates")).doesNotExist();
	}

	@Test
	void rendersExternalVaultSecretStoreAndExternalSecret() throws GitAPIException, IOException {
		configureExternalVaultSecret();
		config.getFeatures().getSecrets().getExternalSecrets().getSecrets().get(0).setRefreshInterval("15m");

		install(createExternalSecretsOperator());

		Path resources = clusterResourcesRepoDir.toPath().resolve(
			"apps/external-secrets/misc/external-vault-resources.yaml"
		);
		String yaml = Files.readString(resources);

		assertThat(yaml)
			.contains("apiVersion: external-secrets.io/v1")
			.contains("kind: SecretStore")
			.contains("name: \"customer-vault\"")
			.contains("namespace: \"customer-app\"")
			.contains("server: \"http://host.k3d.internal:8200\"")
			.contains("name: \"vault-token\"")
			.contains("        tokenSecretRef:")
			.doesNotContain("        appRole:")
			.doesNotContain("        kubernetes:")
			.contains("kind: ExternalSecret")
			.contains("name: \"customer-credentials\"")
			.contains("refreshInterval: \"15m\"")
			.contains("key: \"gop/customer-test\"")
			.contains("secretKey: \"username\"")
			.contains("property: \"username\"")
			.contains("secretKey: \"password\"")
			.contains("property: \"password\"")
			.contains("conversionStrategy: Default")
			.contains("decodingStrategy: None")
			.contains("metadataPolicy: None")
			.doesNotContain("caProvider:");
		assertThat(renderedVaultProvider(yaml)).doesNotContainKey("namespace");
	}

	@ParameterizedTest
	@ValueSource(strings = {"ConfigMap", "Secret"})
	void rendersExternalVaultCaProvider(String type) throws GitAPIException, IOException {
		configureExternalVaultSecret();
		Config.SecretsSchema.ESOSchema.CaProviderSchema caProvider =
			new Config.SecretsSchema.ESOSchema.CaProviderSchema();
		caProvider.setType(type);
		caProvider.setName("external-vault-ca");
		caProvider.setKey("ca.crt");
		config.getFeatures().getSecrets().getExternalSecrets().getVault().setCaProvider(caProvider);

		install(createExternalSecretsOperator());

		String yaml = Files.readString(clusterResourcesRepoDir.toPath().resolve(
			"apps/external-secrets/misc/external-vault-resources.yaml"));
		assertThat(yaml).contains(
			"      caProvider:\n" +
				"        type: \"" + type + "\"\n" +
				"        name: \"external-vault-ca\"\n" +
				"        key: \"ca.crt\""
		);
	}

	@Test
	void rendersVaultEnterpriseNamespace() throws GitAPIException, IOException {
		configureExternalVaultSecret();
		config.getFeatures().getSecrets().getExternalSecrets().getVault().setNamespace("customer/team");

		install(createExternalSecretsOperator());

		assertThat(renderedVaultProvider(renderedVaultResources()))
			.containsEntry("namespace", "customer/team");
	}

	@Test
	void rendersAppRoleWithSecretReference() throws GitAPIException, IOException {
		configureExternalVaultSecret();
		Config.SecretsSchema.ESOSchema.VaultAuthSchema auth =
			config.getFeatures().getSecrets().getExternalSecrets().getVault().getAuth();
		auth.setTokenSecretRef(null);
		Config.SecretsSchema.ESOSchema.AppRoleSchema appRole = new Config.SecretsSchema.ESOSchema.AppRoleSchema();
		appRole.setRoleId("gop-eso-role-id");
		appRole.getSecretRef().setName("vault-approle");
		appRole.getSecretRef().setKey("secret-id");
		auth.setAppRole(appRole);

		install(createExternalSecretsOperator());

		String yaml = renderedVaultResources();
		assertThat(yaml)
			.contains("kind: ExternalSecret")
			.doesNotContain("tokenSecretRef:")
			.doesNotContain("kubernetes:");
		assertThat(renderedVaultAuth(yaml)).isEqualTo(Map.of(
			"appRole", Map.of(
				"path", "approle",
				"roleId", "gop-eso-role-id",
				"secretRef", Map.of("name", "vault-approle", "key", "secret-id")
			)
		));
	}

	@Test
	void rendersKubernetesAuthenticationWithAudiences() throws GitAPIException, IOException {
		configureExternalVaultSecret();
		Config.SecretsSchema.ESOSchema.VaultAuthSchema auth =
			config.getFeatures().getSecrets().getExternalSecrets().getVault().getAuth();
		auth.setTokenSecretRef(null);
		Config.SecretsSchema.ESOSchema.KubernetesAuthSchema kubernetes =
			new Config.SecretsSchema.ESOSchema.KubernetesAuthSchema();
		kubernetes.setRole("gop-eso");
		kubernetes.getServiceAccountRef().setName("eso-vault-auth");
		kubernetes.getServiceAccountRef().setAudiences(List.of("vault", "vault-alternative"));
		auth.setKubernetes(kubernetes);

		install(createExternalSecretsOperator());

		String yaml = renderedVaultResources();
		assertThat(yaml)
			.contains("kind: ExternalSecret")
			.doesNotContain("tokenSecretRef:")
			.doesNotContain("appRole:");
		assertThat(renderedVaultAuth(yaml)).isEqualTo(Map.of(
			"kubernetes", Map.of(
				"mountPath", "kubernetes",
				"role", "gop-eso",
				"serviceAccountRef", Map.of(
					"name", "eso-vault-auth", "audiences", List.of("vault", "vault-alternative")
				)
			)
		));
	}

	@Test
	void omitsKubernetesAudiencesWhenUnconfigured() throws GitAPIException, IOException {
		configureExternalVaultSecret();
		Config.SecretsSchema.ESOSchema.VaultAuthSchema auth =
			config.getFeatures().getSecrets().getExternalSecrets().getVault().getAuth();
		auth.setTokenSecretRef(null);
		Config.SecretsSchema.ESOSchema.KubernetesAuthSchema kubernetes =
			new Config.SecretsSchema.ESOSchema.KubernetesAuthSchema();
		kubernetes.setRole("gop-eso");
		kubernetes.getServiceAccountRef().setName("eso-vault-auth");
		auth.setKubernetes(kubernetes);

		install(createExternalSecretsOperator());

		assertThat(renderedVaultAuth(renderedVaultResources())).isEqualTo(Map.of(
			"kubernetes", Map.of(
				"mountPath", "kubernetes",
				"role", "gop-eso",
				"serviceAccountRef", Map.of("name", "eso-vault-auth")
			)
		));
	}

	@Test
	void omitsRefreshIntervalWhenUnconfigured() throws GitAPIException, IOException {
		configureExternalVaultSecret();

		install(createExternalSecretsOperator());

		Path resources = clusterResourcesRepoDir.toPath().resolve(
			"apps/external-secrets/misc/external-vault-resources.yaml"
		);
		assertThat(Files.readString(resources)).doesNotContain("refreshInterval:");
	}

	@Test
	void doesNotRenderExternalVaultResourcesWithoutManagedSecrets() throws GitAPIException {
		install(createExternalSecretsOperator());

		Path resources = clusterResourcesRepoDir.toPath().resolve(
			"apps/external-secrets/misc/external-vault-resources.yaml"
		);

		assertThat(resources).doesNotExist();
	}

	@Test
	void createsRequiredNetworkPolicies() throws GitAPIException, IOException {
		config.getApplication().setNetpols(true);

		install(createExternalSecretsOperator());

		Path networkPolicy = clusterResourcesRepoDir.toPath().resolve(
			"apps/external-secrets/netpols/allow-required-access-to-external-secrets.yaml"
		);
		String policy = Files.readString(networkPolicy);

		assertThat(policy)
			.contains("name: restrict-external-secrets-ingress")
			.contains("name: allow-required-access-to-external-secrets-webhook")
			.contains("namespace: foo-secrets")
			.contains("app.kubernetes.io/instance: external-secrets")
			.contains("app.kubernetes.io/name: external-secrets-webhook")
			.contains("ingress: []")
			.contains("port: 10250");
	}

	@Test
	void removesRequiredNetworkPoliciesWhenNetworkPoliciesAreDisabled() throws GitAPIException, IOException {
		ExternalSecretsOperator operator = createExternalSecretsOperator();
		Path networkPolicy = clusterResourcesRepoDir.toPath().resolve(
			"apps/external-secrets/netpols/allow-required-access-to-external-secrets.yaml"
		);
		Files.createDirectories(networkPolicy.getParent());
		Files.writeString(networkPolicy, "stale");

		install(operator);

		assertThat(networkPolicy).doesNotExist();
	}

	@Test
	void skipsCrds() throws GitAPIException, IOException {
		config.getApplication().setSkipCrds(true);

		install(createExternalSecretsOperator());

		assertThat(parseActualYaml().get("installCRDs")).isEqualTo(false);
	}

	@Test
	void helmReleaseIsInstalledWithCustomImages() throws GitAPIException, IOException {
		Config.SecretsSchema.ESOSchema.ESOHelmSchema helm = new Config.SecretsSchema.ESOSchema.ESOHelmSchema();
		helm.setImage("localhost:5000/external-secrets/external-secrets:v0.6.1");
		helm.setCertControllerImage("localhost:5000/external-secrets/external-secrets-certcontroller:v0.6.1");
		helm.setWebhookImage("localhost:5000/external-secrets/external-secrets-webhook:v0.6.1");
		config.getFeatures().getSecrets().getExternalSecrets().setHelm(helm);

		install(createExternalSecretsOperator());

		Map<String, Object> valuesYaml = parseActualYaml();
		Map<String, Object> image = (Map<String, Object>) valuesYaml.get("image");
		assertThat(image.get("repository")).isEqualTo("localhost:5000/external-secrets/external-secrets");
		assertThat(image.get("tag")).isEqualTo("v0.6.1");

		Map<String, Object> certController = (Map<String, Object>) valuesYaml.get("certController");
		Map<String, Object> certControllerImage = (Map<String, Object>) certController.get("image");
		assertThat(certControllerImage.get("repository"))
			.isEqualTo("localhost:5000/external-secrets/external-secrets-certcontroller");
		assertThat(certControllerImage.get("tag")).isEqualTo("v0.6.1");

		Map<String, Object> webhook = (Map<String, Object>) valuesYaml.get("webhook");
		Map<String, Object> webhookImage = (Map<String, Object>) webhook.get("image");
		assertThat(webhookImage.get("repository"))
			.isEqualTo("localhost:5000/external-secrets/external-secrets-webhook");
		assertThat(webhookImage.get("tag")).isEqualTo("v0.6.1");
	}

	@Test
	void setsPodResourceLimitsAndRequests() throws GitAPIException, IOException {
		config.getApplication().setPodResources(true);

		install(createExternalSecretsOperator());

		assertThat((Map<String, Object>) parseActualYaml().get("resources")).containsKeys("limits", "requests");
		assertThat((Map<String, Object>) ((Map<String, Object>) parseActualYaml().get("webhook")).get("resources"))
			.containsKeys("limits", "requests");
		assertThat((Map<String, Object>) ((Map<String, Object>) parseActualYaml().get("certController")).get("resources"))
			.containsKeys("limits", "requests");
	}

	@Test
	void helmReleaseIsInstalledInAirGappedMode() throws GitAPIException, IOException {
		when(gitHandler.getResourcesScm()).thenReturn(gitProvider);
		when(gitProvider.repoUrl(any())).thenReturn("http://scmm.foo-scm-manager.svc.cluster.local/scm/repo/a/b");
		when(airGappedUtils.mirrorHelmRepoToGit(any(HelmChartConfig.class))).thenReturn("a/b");

		config.getApplication().setMirrorRepos(true);

		Path rootChartsFolder = Files.createTempDirectory(getClass().getSimpleName());
		config.getApplication().setLocalHelmChartFolder(rootChartsFolder.toString());

		Path sourceChart = rootChartsFolder.resolve("external-secrets");
		Files.createDirectories(sourceChart);

		Map<String, Object> chartYaml = Map.of("version", "1.2.3");
		fileSystemUtils.writeYaml(chartYaml, sourceChart.resolve("Chart.yaml").toFile());

		install(createExternalSecretsOperator());

		ArgumentCaptor<HelmChartConfig> helmConfig = ArgumentCaptor.forClass(HelmChartConfig.class);
		verify(airGappedUtils).mirrorHelmRepoToGit(helmConfig.capture());
		assertThat(helmConfig.getValue().chart()).isEqualTo("external-secrets");
		assertThat(helmConfig.getValue().repoURL()).isEqualTo("https://charts.external-secrets.io");
		assertThat(helmConfig.getValue().version()).isEqualTo("2.14.0");

		verify(deployer).deployFeature(
			eq("http://scmm.foo-scm-manager.svc.cluster.local/scm/repo/a/b"),
			eq("external-secrets"),
			eq("."),
			eq("1.2.3"),
			eq("foo-secrets"),
			eq("external-secrets"),
			eq(temporaryYamlFile),
			eq(RepoType.GIT),
			eq(false),
			eq(deploymentContext),
			eq(repositoryWorkspace)
		);
	}

	@Test
	void deploysImagePullSecretsForProxyRegistry() throws GitAPIException, IOException {
		config.getRegistry().setCreateImagePullSecrets(true);
		config.getRegistry().setProxyUrl("proxy-url");
		config.getRegistry().setProxyUsername("proxy-user");
		config.getRegistry().setProxyPassword("proxy-pw");

		Config.SecretsSchema.ESOSchema.ESOHelmSchema helm = new Config.SecretsSchema.ESOSchema.ESOHelmSchema();
		helm.setCertControllerImage("some:thing");
		helm.setWebhookImage("some:thing");
		config.getFeatures().getSecrets().getExternalSecrets().setHelm(helm);

		install(createExternalSecretsOperator());

		List<Map<String, String>> expectedImagePullSecrets = List.of(Map.of("name", "proxy-registry"));
		assertThat(parseActualYaml().get("imagePullSecrets")).isEqualTo(expectedImagePullSecrets);
		assertThat(((Map<String, Object>) parseActualYaml().get("certController")).get("imagePullSecrets"))
			.isEqualTo(expectedImagePullSecrets);
		assertThat(((Map<String, Object>) parseActualYaml().get("webhook")).get("imagePullSecrets"))
			.isEqualTo(expectedImagePullSecrets);
	}

	private void configureExternalVaultSecret() {
		Config.SecretsSchema.ESOSchema externalSecrets = config.getFeatures().getSecrets().getExternalSecrets();
		externalSecrets.getVault().setStoreName("customer-vault");
		externalSecrets.getVault().setServer("http://host.k3d.internal:8200");
		externalSecrets.getVault().setPath("secret");
		externalSecrets.getVault().setVersion("v2");
		Config.SecretsSchema.ESOSchema.TokenSecretRefSchema tokenSecretRef =
			new Config.SecretsSchema.ESOSchema.TokenSecretRefSchema();
		tokenSecretRef.setName("vault-token");
		tokenSecretRef.setKey("token");
		externalSecrets.getVault().getAuth().setTokenSecretRef(tokenSecretRef);

		Config.SecretsSchema.ESOSchema.ExternalSecretSchema secret =
			new Config.SecretsSchema.ESOSchema.ExternalSecretSchema();
		secret.setName("customer-credentials");
		secret.setNamespace("customer-app");
		secret.setRemoteKey("gop/customer-test");
		secret.setData(Map.of("username", "username", "password", "password"));
		externalSecrets.setSecrets(List.of(secret));
	}

	private ExternalSecretsOperator createExternalSecretsOperator() throws GitAPIException {
		FileSystemUtils fileSystemUtils = new FileSystemUtils() {
			@Override
			public Path writeTempFile(Map<String, Object> mergeMap) {
				Path ret = super.writeTempFile(mergeMap);
				temporaryYamlFile = Path.of(ret.toString().replace(".ftl", ""));
				// Path after template invocation
				return ret;
			}
		};

		TestGitRepoFactory repoFactory = new TestGitRepoFactory(config, new FileSystemUtils()) {
			@Override
			public GitRepo create(String repoTarget, GitProvider gitProvider) {
				GitRepo repo = super.create(repoTarget, gitProvider);
				clusterResourcesRepoDir = new File(repo.getAbsoluteLocalRepoTmpDir());
				return repo;
			}
		};

		GitRepo clusterResourcesRepo = repoFactory.create(
			"argocd/cluster-resources",
			scmManagerMock
		);

		repositoryWorkspace = spy(new RepositoryWorkspace(clusterResourcesRepo));
		doNothing().when(repositoryWorkspace).commitAndPushClusterResourcesChanges(anyString());

		return new ExternalSecretsOperator(
			fileSystemUtils,
			deployer,
			k8sClient,
			helmClient,
			airGappedUtils,
			gitHandler,
			imagePullSecretCreator,
			new ExternalSecretsOperatorToolConfigMapper(config)
		);
	}

	private static String renderedClusterScopedResources() {
		return """
			---
			apiVersion: apiextensions.k8s.io/v1
			kind: CustomResourceDefinition
			metadata:
			  name: externalsecrets.external-secrets.io
			---
			apiVersion: rbac.authorization.k8s.io/v1
			kind: ClusterRole
			metadata:
			  name: external-secrets-controller
			---
			apiVersion: admissionregistration.k8s.io/v1
			kind: ValidatingWebhookConfiguration
			metadata:
			  name: external-secrets-webhook
			""";
	}

	private boolean install(ExternalSecretsOperator operator) {
		deploymentContext = new ContextBuilder(config).build();
		return operator.execute(deploymentContext, repositoryWorkspace);
	}

	private String renderedVaultResources() throws IOException {
		return Files.readString(clusterResourcesRepoDir.toPath().resolve(
			"apps/external-secrets/misc/external-vault-resources.yaml"
		));
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> renderedVaultAuth(String yaml) throws IOException {
		return (Map<String, Object>) renderedVaultProvider(yaml).get("auth");
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> renderedVaultProvider(String yaml) throws IOException {
		Map<String, Object> store = YAML_MAPPER.readValue(yaml.split("(?m)^---\\s*$", 2)[0], YAML_MAP_TYPE);
		Map<String, Object> spec = (Map<String, Object>) store.get("spec");
		Map<String, Object> provider = (Map<String, Object>) spec.get("provider");
		return (Map<String, Object>) provider.get("vault");
	}

	private Map<String, Object> parseActualYaml() throws IOException {
		return YAML_MAPPER.readValue(temporaryYamlFile.toFile(), YAML_MAP_TYPE);
	}
}
