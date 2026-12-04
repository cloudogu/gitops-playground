package com.cloudogu.gitops.tools.externalsecrets;

import com.cloudogu.gitops.application.context.DeploymentContext;
import com.cloudogu.gitops.config.Config;
import com.cloudogu.gitops.tools.common.HelmChartConfig;
import com.cloudogu.gitops.tools.common.ImagePullSecretConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExternalSecretsOperatorToolConfigMapperTest {

	@Test
	void mapsAllRelevantValuesFromDeploymentContextAndConfig() {
		Config config = new Config();
		config.getApplication().setNamePrefix("test-");
		config.getApplication().setLocalHelmChartFolder("/charts");
		config.getApplication().setPodResources(true);
		config.getApplication().setSkipCrds(true);
		config.getApplication().setNetpols(true);
		config.getRegistry().setCreateImagePullSecrets(true);
		config.getRegistry().setProxyUrl("proxy.example.org");
		config.getRegistry().setUrl("registry.example.org");
		config.getRegistry().setProxyUsername("proxy-user");
		config.getRegistry().setReadOnlyUsername("read-only-user");
		config.getRegistry().setUsername("registry-user");
		config.getRegistry().setProxyPassword("proxy-password");
		config.getRegistry().setReadOnlyPassword("read-only-password");
		config.getRegistry().setPassword("registry-password");
		config.getFeatures().getSecrets().getExternalSecrets().setActive(true);
		config.getFeatures().getSecrets().setNamespace("external-secrets");
		// Intentionally differs from the DeploymentContext to verify the derived ArgoCD mode comes from the context.
		config.getFeatures().getArgocd().setOperator(false);
		config.getFeatures().getSecrets().getExternalSecrets().getHelm().setRepoURL("https://eso.example.org");
		config.getFeatures().getSecrets().getExternalSecrets().getHelm().setChart("eso-chart");
		config.getFeatures().getSecrets().getExternalSecrets().getHelm().setVersion("2.3.4");
		config.getFeatures().getSecrets().getExternalSecrets().getHelm().setValues(Map.of("replicas", 3));
		config.getFeatures().getSecrets().getExternalSecrets().getHelm().setImage("eso-image");
		config.getFeatures().getSecrets().getExternalSecrets().getHelm().setCertControllerImage("cert-controller-image");
		config.getFeatures().getSecrets().getExternalSecrets().getHelm().setWebhookImage("webhook-image");
		Config.SecretsSchema.ESOSchema.ExternalVaultSchema externalVault =
			config.getFeatures().getSecrets().getExternalSecrets().getVault();
		externalVault.setStoreName("customer-vault");
		externalVault.setServer("https://vault.example.org");
		externalVault.setNamespace("customer/team");
		externalVault.setPath("customer-secrets");
		externalVault.setVersion("v2");
		Config.SecretsSchema.ESOSchema.CaProviderSchema caProvider =
			new Config.SecretsSchema.ESOSchema.CaProviderSchema();
		caProvider.setType("ConfigMap");
		caProvider.setName("external-vault-ca");
		caProvider.setKey("ca.crt");
		externalVault.setCaProvider(caProvider);
		Config.SecretsSchema.ESOSchema.TokenSecretRefSchema tokenSecretRef =
			new Config.SecretsSchema.ESOSchema.TokenSecretRefSchema();
		tokenSecretRef.setName("vault-token");
		tokenSecretRef.setKey("token");
		externalVault.getAuth().setTokenSecretRef(tokenSecretRef);
		Config.SecretsSchema.ESOSchema.ExternalSecretSchema externalSecret =
			new Config.SecretsSchema.ESOSchema.ExternalSecretSchema();
		externalSecret.setName("customer-credentials");
		externalSecret.setNamespace("customer-app");
		externalSecret.setRemoteKey("gop/customer");
		externalSecret.setRefreshInterval("15m");
		externalSecret.setData(Map.of("username", "username", "password", "password"));
		config.getFeatures().getSecrets().getExternalSecrets().setSecrets(List.of(externalSecret));

		ExternalSecretsOperatorToolConfig actual = new ExternalSecretsOperatorToolConfigMapper(config).map(context());

		assertThat(actual).isEqualTo(ExternalSecretsOperatorToolConfig.builder()
																	  .active(true)
																	  .namespace("test-external-secrets")
																	  .operator(true)
																	  .netpols(true)
																	  .skipCrds(true)
																	  .helm(HelmChartConfig.builder()
																						   .repoURL(
																							   "https://eso.example.org")
																						   .chart("eso-chart")
																						   .version("2.3.4")
																						   .values(Map.of(
																							   "replicas",
																							   3
																						   ))
																						   .localHelmChartFolder(
																							   "/charts")
																						   .build())
																	  .imagePullSecret(imagePullSecret())
																	  .externalVault(ExternalVaultConfig.builder()
																	    .storeName("customer-vault")
																	    .server("https://vault.example.org")
													    .namespace("customer/team")
																	    .path("customer-secrets")
																	    .version("v2")
																	    .caProvider(new ExternalVaultConfig.CaProvider(
																	        "ConfigMap", "external-vault-ca", "ca.crt"))
																	    .auth(new ExternalVaultConfig.TokenSecretRef("vault-token", "token"))
																	    .targetNamespaces(List.of("customer-app"))
																	    .build())
																	  .managedSecrets(List.of(ManagedExternalSecretConfig.builder()
																	    .name("customer-credentials")
																	    .namespace("customer-app")
																	    .remoteKey("gop/customer")
																	    .refreshInterval("15m")
																	    .data(Map.of("username", "username", "password", "password"))
																	    .build()))
																	  .templateConfig(Map.of(
																		  "application",
																		  Map.of(
																			  "podResources",
																			  true,
																			  "skipCrds",
																			  true
																		  ),
																		  "features",
																		  Map.of(
																			  "argocd", Map.of("operator", true),
																			  "secrets", Map.of(
																				  "externalSecrets", Map.of(
																					  "helm", Map.of(
																						  "image",
																						  "eso-image",
																						  "certControllerImage",
																						  "cert-controller-image",
																						  "webhookImage",
																						  "webhook-image"
																					  )
																				  )
																			  )
																		  ),
																		  "registry",
																		  Map.of("createImagePullSecrets", true)
																	  ))
																	  .build());
	}

	@Test
	void rejectsManagedSecretsWithoutExternalVaultConnection() {
		Config config = new Config();
		Config.SecretsSchema.ESOSchema.ExternalSecretSchema externalSecret =
			new Config.SecretsSchema.ESOSchema.ExternalSecretSchema();
		externalSecret.setName("customer-credentials");
		externalSecret.setNamespace("customer-app");
		externalSecret.setRemoteKey("gop/customer");
		externalSecret.setData(Map.of("password", "password"));
		config.getFeatures().getSecrets().getExternalSecrets().setSecrets(List.of(externalSecret));

		IllegalArgumentException exception = org.junit.jupiter.api.Assertions.assertThrows(
			IllegalArgumentException.class,
			() -> new ExternalSecretsOperatorToolConfigMapper(config).map(context())
		);

		assertThat(exception.getMessage())
			.isEqualTo("features.secrets.externalSecrets.vault.server must be configured when external Vault secrets are used");
	}

	@ParameterizedTest
	@CsvSource({
		"File,external-vault-ca,ca.crt,type must be Secret or ConfigMap",
		"ConfigMap,'',ca.crt,name must be configured when external Vault secrets are used",
		"ConfigMap,external-vault-ca,'',key must be configured when external Vault secrets are used"
	})
	void rejectsInvalidExternalVaultCaProvider(String type, String name, String key, String expectedError) {
		Config config = new Config();
		Config.SecretsSchema.ESOSchema externalSecrets = config.getFeatures().getSecrets().getExternalSecrets();
		externalSecrets.getVault().setServer("https://vault.example.org");
		Config.SecretsSchema.ESOSchema.TokenSecretRefSchema tokenSecretRef =
			new Config.SecretsSchema.ESOSchema.TokenSecretRefSchema();
		tokenSecretRef.setName("vault-token");
		externalSecrets.getVault().getAuth().setTokenSecretRef(tokenSecretRef);
		Config.SecretsSchema.ESOSchema.CaProviderSchema caProvider =
			new Config.SecretsSchema.ESOSchema.CaProviderSchema();
		caProvider.setType(type);
		caProvider.setName(name);
		caProvider.setKey(key);
		externalSecrets.getVault().setCaProvider(caProvider);
		Config.SecretsSchema.ESOSchema.ExternalSecretSchema secret =
			new Config.SecretsSchema.ESOSchema.ExternalSecretSchema();
		secret.setName("customer-credentials");
		secret.setNamespace("customer-app");
		secret.setRemoteKey("gop/customer");
		secret.setData(Map.of("password", "password"));
		externalSecrets.setSecrets(List.of(secret));

		IllegalArgumentException exception = org.junit.jupiter.api.Assertions.assertThrows(
			IllegalArgumentException.class,
			() -> new ExternalSecretsOperatorToolConfigMapper(config).map(context())
		);
		assertThat(exception.getMessage())
			.isEqualTo("features.secrets.externalSecrets.vault.caProvider." + expectedError);
	}

	@Test
	void mapsAppRoleAuthentication() {
		Config config = configWithExternalSecret();
		Config.SecretsSchema.ESOSchema.AppRoleSchema appRole =
			new Config.SecretsSchema.ESOSchema.AppRoleSchema();
		appRole.setRoleId("gop-eso-role-id");
		appRole.getSecretRef().setName("vault-approle");
		appRole.getSecretRef().setKey("secret-id");
		config.getFeatures().getSecrets().getExternalSecrets().getVault().getAuth().setAppRole(appRole);

		ExternalVaultConfig vault = new ExternalSecretsOperatorToolConfigMapper(config).map(context()).externalVault();
		assertThat(vault.auth()).isEqualTo(new ExternalVaultConfig.AppRole(
			"approle", "gop-eso-role-id", new ExternalVaultConfig.SecretRef("vault-approle", "secret-id")
		));
	}

	@Test
	void mapsKubernetesAuthentication() {
		Config config = configWithExternalSecret();
		Config.SecretsSchema.ESOSchema.KubernetesAuthSchema kubernetes =
			new Config.SecretsSchema.ESOSchema.KubernetesAuthSchema();
		kubernetes.setRole("gop-eso");
		kubernetes.getServiceAccountRef().setName("eso-vault-auth");
		kubernetes.getServiceAccountRef().setAudiences(List.of("vault"));
		config.getFeatures().getSecrets().getExternalSecrets().getVault().getAuth().setKubernetes(kubernetes);

		ExternalVaultConfig vault = new ExternalSecretsOperatorToolConfigMapper(config).map(context()).externalVault();
		assertThat(vault.auth()).isEqualTo(new ExternalVaultConfig.KubernetesAuth(
			"kubernetes", "gop-eso", new ExternalVaultConfig.ServiceAccountRef("eso-vault-auth", List.of("vault"))
		));
	}

	@Test
	void requiresExactlyOneVaultAuthMethod() {
		Config config = configWithExternalSecret();
		String expectedError = "features.secrets.externalSecrets.vault.auth must configure exactly one of "
			+ "tokenSecretRef, appRole, or kubernetes";
		ExternalSecretsOperatorToolConfigMapper mapper = new ExternalSecretsOperatorToolConfigMapper(config);
		DeploymentContext deploymentContext = context();

		IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
			() -> mapper.map(deploymentContext));
		assertThat(missing.getMessage()).isEqualTo(expectedError);

		Config.SecretsSchema.ESOSchema.VaultAuthSchema auth =
			config.getFeatures().getSecrets().getExternalSecrets().getVault().getAuth();
		auth.setTokenSecretRef(new Config.SecretsSchema.ESOSchema.TokenSecretRefSchema());
		auth.setAppRole(new Config.SecretsSchema.ESOSchema.AppRoleSchema());

		IllegalArgumentException multiple = assertThrows(IllegalArgumentException.class,
			() -> mapper.map(deploymentContext));
		assertThat(multiple.getMessage()).isEqualTo(expectedError);
	}

	@Test
	void rejectsAppRoleWithoutSecretIdReference() {
		Config config = configWithExternalSecret();
		Config.SecretsSchema.ESOSchema.AppRoleSchema appRole =
			new Config.SecretsSchema.ESOSchema.AppRoleSchema();
		appRole.setRoleId("gop-eso-role-id");
		config.getFeatures().getSecrets().getExternalSecrets().getVault().getAuth().setAppRole(appRole);

		ExternalSecretsOperatorToolConfigMapper mapper = new ExternalSecretsOperatorToolConfigMapper(config);
		DeploymentContext deploymentContext = context();
		IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
			() -> mapper.map(deploymentContext));
		assertThat(exception.getMessage())
			.isEqualTo("features.secrets.externalSecrets.vault.auth.appRole.secretRef.name "
				+ "must be configured when external Vault secrets are used");
	}

	@Test
	void rejectsKubernetesAuthWithoutServiceAccount() {
		Config config = configWithExternalSecret();
		Config.SecretsSchema.ESOSchema.KubernetesAuthSchema kubernetes =
			new Config.SecretsSchema.ESOSchema.KubernetesAuthSchema();
		kubernetes.setRole("gop-eso");
		config.getFeatures().getSecrets().getExternalSecrets().getVault().getAuth().setKubernetes(kubernetes);

		ExternalSecretsOperatorToolConfigMapper mapper = new ExternalSecretsOperatorToolConfigMapper(config);
		DeploymentContext deploymentContext = context();
		IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
			() -> mapper.map(deploymentContext));
		assertThat(exception.getMessage())
			.isEqualTo("features.secrets.externalSecrets.vault.auth.kubernetes.serviceAccountRef.name "
				+ "must be configured when external Vault secrets are used");
	}

	@Test
	void rejectsBlankKubernetesAudience() {
		Config config = configWithExternalSecret();
		Config.SecretsSchema.ESOSchema.KubernetesAuthSchema kubernetes =
			new Config.SecretsSchema.ESOSchema.KubernetesAuthSchema();
		kubernetes.setRole("gop-eso");
		kubernetes.getServiceAccountRef().setName("eso-vault-auth");
		kubernetes.getServiceAccountRef().setAudiences(List.of(" "));
		config.getFeatures().getSecrets().getExternalSecrets().getVault().getAuth().setKubernetes(kubernetes);

		ExternalSecretsOperatorToolConfigMapper mapper = new ExternalSecretsOperatorToolConfigMapper(config);
		DeploymentContext deploymentContext = context();
		IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
			() -> mapper.map(deploymentContext));
		assertThat(exception.getMessage())
			.isEqualTo("features.secrets.externalSecrets.vault.auth.kubernetes.serviceAccountRef.audiences[] "
				+ "must be configured when external Vault secrets are used");
	}

	private static Config configWithExternalSecret() {
		Config config = new Config();
		Config.SecretsSchema.ESOSchema externalSecrets = config.getFeatures().getSecrets().getExternalSecrets();
		externalSecrets.getVault().setServer("https://vault.example.org");
		Config.SecretsSchema.ESOSchema.ExternalSecretSchema secret =
			new Config.SecretsSchema.ESOSchema.ExternalSecretSchema();
		secret.setName("customer-credentials");
		secret.setNamespace("customer-app");
		secret.setRemoteKey("gop/customer");
		secret.setData(Map.of("password", "password"));
		externalSecrets.setSecrets(List.of(secret));
		return config;
	}

	private static DeploymentContext context() {
		return new DeploymentContext(
			DeploymentContext.TenantMode.SINGLE_TENANT,
			DeploymentContext.ScmManagerDeploymentMode.EXTERNAL,
			DeploymentContext.ArgoCdDeploymentMode.OPERATOR,
			false,
			DeploymentContext.ClusterDistribution.KUBERNETES
		);
	}

	private static ImagePullSecretConfig imagePullSecret() {
		return ImagePullSecretConfig.builder()
									.create(true)
									.proxyUrl("proxy.example.org")
									.url("registry.example.org")
									.proxyUsername("proxy-user")
									.readOnlyUsername("read-only-user")
									.username("registry-user")
									.proxyPassword("proxy-password")
									.readOnlyPassword("read-only-password")
									.password("registry-password")
									.build();
	}
}
