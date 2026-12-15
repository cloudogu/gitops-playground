package com.cloudogu.gitops.infrastructure.kubernetes.api;

import com.cloudogu.gitops.config.Config;
import com.cloudogu.gitops.config.Credentials;
import com.cloudogu.gitops.utils.Tuple;
import io.fabric8.kubernetes.api.model.ConfigMap;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeListBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.DefaultMockServer;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@EnableKubernetesMockClient
@SuppressWarnings("unchecked")
class K8sClientTest {

	private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
	private static final TypeReference<Map<String, Object>> JSON_MAP_TYPE = new TypeReference<>() {
	};
	private static final TypeReference<List<Map<String, Object>>> JSON_LIST_TYPE = new TypeReference<>() {
	};

	private static final String CRD_COLLECTION = "/apis/apiextensions.k8s.io/v1/customresourcedefinitions";
	private static final String WIDGET_CRD = "widgets.example.com";
	private static final String WIDGET_CRD_PATH = CRD_COLLECTION + "/" + WIDGET_CRD;
	private static final String GADGET_CRD = "gadgets.example.com";
	private static final String GADGET_CRD_PATH = CRD_COLLECTION + "/" + GADGET_CRD;
	private static final String ADMISSION_POLICY = """
		apiVersion: admissionregistration.k8s.io/v1
		kind: ValidatingAdmissionPolicy
		metadata:
		  name: safe-upgrades.gateway.networking.k8s.io
		""";

	KubernetesMockServer server;
	KubernetesClient client;

	private K8sClient k8sApiClient;

	@TempDir
	Path tempDir;

	@BeforeEach
	void setup() {
		k8sApiClient = new K8sClient();
		k8sApiClient.setClient(client);
		k8sApiClient.sleepTimeMillis = 10; // Speed up tests
		k8sApiClient.defaultRetries = 3;
	}

	@Test
	void resourceExistsReturnsTrueForExistingResource() {
		var pod = new PodBuilder()
			.withNewMetadata()
			.withName("test-pod")
			.withNamespace("test-ns")
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns/pods/test-pod")
			  .andReturn(200, pod)
			  .once();

		assertThat(k8sApiClient.resourceExists("pod", "test-pod", "test-ns")).isTrue();
	}

	@Test
	void resourceExistsReturnsFalseForMissingResource() {
		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns/pods/missing-pod")
			  .andReturn(404, new StatusBuilder().withCode(404).withReason("NotFound").build())
			  .once();

		assertThat(k8sApiClient.resourceExists("pod", "missing-pod", "test-ns")).isFalse();
	}

	@Test
	void resourceExistsSupportsCustomResourceDefinitionAlias() {
		server.expect()
			  .get()
			  .withPath("/apis/apiextensions.k8s.io/v1/customresourcedefinitions/applications.argoproj.io")
			  .andReturn(
			      200, Map.of(
					  "apiVersion", "apiextensions.k8s.io/v1",
					  "kind", "CustomResourceDefinition",
					  "metadata", Map.of("name", "applications.argoproj.io")
				  )
		      )
			  .once();

		assertThat(k8sApiClient.resourceExists("crd", "applications.argoproj.io", "")).isTrue();
	}

	@Test
	void resourceExistsFallsBackToCrdForCustomResource() {
		server.expect()
			  .get()
			  .withPath("/apis")
			  .andReturn(200, Map.of("groups", List.of()))
			  .once();

		server.expect()
			  .get()
			  .withPath("/apis/apiextensions.k8s.io/v1/customresourcedefinitions")
			  .andReturn(
				  200, Map.of(
					  "apiVersion", "apiextensions.k8s.io/v1",
					  "kind", "CustomResourceDefinitionList",
					  "items", List.of(Map.of(
						  "apiVersion", "apiextensions.k8s.io/v1",
						  "kind", "CustomResourceDefinition",
						  "metadata", Map.of("name", "applications.argoproj.io"),
						  "spec", Map.of(
							  "group", "argoproj.io",
							  "scope", "Namespaced",
							  "names", Map.of(
								  "kind", "Application",
								  "plural", "applications",
								  "singular", "application"
							  ),
							  "versions", List.of(Map.of(
								  "name", "v1alpha1",
								  "served", true,
								  "storage", true
							  ))
						  )
					  ))
				  )
			  )
			  .once();

		GenericKubernetesResource bootstrap = new GenericKubernetesResourceBuilder()
			.withApiVersion("argoproj.io/v1alpha1")
			.withKind("Application")
			.withNewMetadata()
			.withName("bootstrap")
			.withNamespace("argocd")
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/apis/argoproj.io/v1alpha1/namespaces/argocd/applications/bootstrap")
			  .andReturn(200, bootstrap)
			  .once();

		assertThat(k8sApiClient.resourceExists("application", "bootstrap", "argocd")).isTrue();
	}

	// ========================================
	// Node Operations Tests
	// ========================================

	@Test
	void waitForNodeReturnsFirstNodeName() {
		var node = new NodeBuilder()
			.withNewMetadata()
			.withName("test-node-1")
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/nodes")
			  .andReturn(200, new NodeListBuilder().withItems(node).build())
			  .once();

		String nodeName = k8sApiClient.waitForNode();

		assertThat(nodeName).isEqualTo("test-node-1");
	}

	@Test
	void waitForNodeRetriesWhenNoNodesAvailable() {
		server.expect()
			  .get()
			  .withPath("/api/v1/nodes")
			  .andReturn(200, new NodeListBuilder().build())
			  .times(2);

		var node = new NodeBuilder()
			.withNewMetadata()
			.withName("test-node-1")
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/nodes")
			  .andReturn(200, new NodeListBuilder().withItems(node).build())
			  .once();

		String nodeName = k8sApiClient.waitForNode();

		assertThat(nodeName).isEqualTo("test-node-1");
	}

	@Test
	void waitForNodeThrowsExceptionAfterMaxRetries() {
		// Given
		server.expect()
			  .get()
			  .withPath("/api/v1/nodes")
			  .andReturn(200, new NodeListBuilder().build())
			  .times(k8sApiClient.defaultRetries + 1);

		// When/Then
		var exception = assertThrows(RuntimeException.class, () -> k8sApiClient.waitForNode());
		assertThat(exception.getMessage()).contains("Failed to retrieve node");
	}

	@Test
	void waitForInternalNodeIpReturnsNodeInternalIP() {
		// Given - First call for waitForNode
		var node = new NodeBuilder()
			.withNewMetadata()
			.withName("test-node-1")
			.endMetadata()
			.withNewStatus()
			.addNewAddress()
			.withType("InternalIP")
			.withAddress("192.168.1.100")
			.endAddress()
			.endStatus()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/nodes")
			  .andReturn(200, new NodeListBuilder().withItems(node).build())
			  .once();

		// Second call for waitForInternalNodeIp
		server.expect()
			  .get()
			  .withPath("/api/v1/nodes/test-node-1")
			  .andReturn(200, node)
			  .once();

		String ip = k8sApiClient.waitForInternalNodeIp();

		assertThat(ip).isEqualTo("192.168.1.100");
	}

	@Test
	void waitForInternalNodeIpIgnoresIPv6Addresses() {
		var node = new NodeBuilder()
			.withNewMetadata()
			.withName("test-node-1")
			.endMetadata()
			.withNewStatus()
			.addNewAddress()
			.withType("InternalIP")
			.withAddress("192.168.1.100")
			.endAddress()
			.addNewAddress()
			.withType("InternalIP")
			.withAddress("fe80::1")
			.endAddress()
			.endStatus()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/nodes")
			  .andReturn(200, new NodeListBuilder().withItems(node).build())
			  .once();

		server.expect()
			  .get()
			  .withPath("/api/v1/nodes/test-node-1")
			  .andReturn(200, node)
			  .once();

		String ip = k8sApiClient.waitForInternalNodeIp();

		assertThat(ip).isEqualTo("192.168.1.100");
	}

	// ========================================
	// Service Operations Tests
	// ========================================

	@Test
	void waitForNodePortReturnsServiceNodePort() {
		// Given
		var service = new ServiceBuilder()
			.withNewMetadata()
			.withName("test-service")
			.withNamespace("test-ns")
			.endMetadata()
			.withNewSpec()
			.addNewPort()
			.withPort(8080)
			.withNodePort(30080)
			.endPort()
			.endSpec()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns/services/test-service")
			  .andReturn(200, service)
			  .once();

		// When
		String nodePort = k8sApiClient.waitForNodePort("test-service", "test-ns");

		// Then
		assertThat(nodePort).isEqualTo("30080");
	}

	@Test
	void createServiceNodePortCreatesServiceWithNodePort() throws InterruptedException {
		// Given
		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces/default/services")
			  .andReturn(
				  201, new ServiceBuilder()
					  .withNewMetadata()
					  .withName("my-service")
					  .withNamespace("default")
					  .endMetadata()
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createServiceNodePort("my-service", "8080:80", "30000", "");

		// Then
		var request = server.getLastRequest();
		assertThat(request.getMethod()).isEqualTo("POST");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/default/services");

		Map<String, Object> body = parseJson(request.getUtf8Body());
		Map<String, Object> metadata = (Map<String, Object>) body.get("metadata");
		Map<String, Object> spec = (Map<String, Object>) body.get("spec");
		List<Map<String, Object>> ports = (List<Map<String, Object>>) spec.get("ports");

		assertThat(metadata.get("name")).isEqualTo("my-service");
		assertThat(metadata.get("namespace")).isEqualTo("default");
		assertThat(spec.get("type")).isEqualTo("NodePort");
		assertThat(ports).hasSize(1);
		assertThat(ports.get(0).get("port")).isEqualTo(8080);
		assertThat(ports.get(0).get("targetPort")).isEqualTo(80);
		assertThat(ports.get(0).get("nodePort")).isEqualTo(30000);
	}

	@Test
	void createServiceNodePortCreatesServiceWithoutExplicitNodePort() throws InterruptedException {
		// Given
		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces/test-ns/services")
			  .andReturn(
				  201, new ServiceBuilder()
					  .withNewMetadata()
					  .withName("my-service")
					  .withNamespace("test-ns")
					  .endMetadata()
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createServiceNodePort("my-service", "8080:80", "", "test-ns");

		// Then
		var request = server.getLastRequest();
		assertThat(request.getMethod()).isEqualTo("POST");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/test-ns/services");

		Map<String, Object> body = parseJson(request.getUtf8Body());
		Map<String, Object> spec = (Map<String, Object>) body.get("spec");
		List<Map<String, Object>> ports = (List<Map<String, Object>>) spec.get("ports");

		assertThat(spec.get("type")).isEqualTo("NodePort");
		assertThat(ports).hasSize(1);
		assertThat(ports.get(0).get("port")).isEqualTo(8080);
		assertThat(ports.get(0).get("targetPort")).isEqualTo(80);
		assertThat(ports.get(0).get("nodePort")).isNull();
	}

	// ========================================
	// Namespace Operations Tests
	// ========================================

	@Test
	void createNamespaceCreatesNewNamespace() throws InterruptedException {
		// Given
		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns")
			  .andReturn(404, "")
			  .once();
		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces")
			  .andReturn(
				  201, new NamespaceBuilder()
					  .withNewMetadata()
					  .withName("test-ns")
					  .endMetadata()
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createNamespace("test-ns");

		// Then
		var request = server.getLastRequest();
		assertThat(request.getMethod()).isEqualTo("POST");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces");
		Map<String, Object> body = parseJson(request.getUtf8Body());
		assertThat(body.get("kind")).isEqualTo("Namespace");
		assertThat(((Map<String, Object>) body.get("metadata")).get("name")).isEqualTo("test-ns");
	}

	@Test
	void createNamespaceCreatesOpenShiftProjectWhenOpenshiftConfigIsEnabled() throws InterruptedException {
		// Given
		Config config = Config.fromMap(Map.of("application", Map.of("openshift", true)));
		k8sApiClient.setGopConfig(config);

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-project")
			  .andReturn(404, "")
			  .once();

		server.expect()
			  .post()
			  .withPath("/apis/project.openshift.io/v1/projects")
			  .andReturn(
				  201, new GenericKubernetesResourceBuilder()
					  .withApiVersion("project.openshift.io/v1")
					  .withKind("Project")
					  .withNewMetadata()
					  .withName("test-project")
					  .endMetadata()
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createNamespace("test-project");

		// Then
		Map<String, Object> requestBody = parseJson(server.getLastRequest().getUtf8Body());
		assertThat(requestBody.get("kind")).isEqualTo("Project");
		assertThat(((Map<String, Object>) requestBody.get("metadata")).get("name")).isEqualTo("test-project");
	}

	@Test
	void createNamespaceCreatesKubernetesNamespaceWhenOpenshiftConfigIsDisabled() throws InterruptedException {
		// Given
		Config config = Config.fromMap(Map.of("application", Map.of("openshift", false)));
		k8sApiClient.setGopConfig(config);

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns")
			  .andReturn(404, "")
			  .once();

		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces")
			  .andReturn(
				  201, new NamespaceBuilder()
					  .withNewMetadata()
					  .withName("test-ns")
					  .endMetadata()
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createNamespace("test-ns");

		// Then
		Map<String, Object> requestBody = parseJson(server.getLastRequest().getUtf8Body());
		assertThat(requestBody.get("kind")).isEqualTo("Namespace");
		assertThat(((Map<String, Object>) requestBody.get("metadata")).get("name")).isEqualTo("test-ns");
	}

	@Test
	void createNamespaceDoesNotCreateExistingNamespace() throws InterruptedException {
		// Given
		var namespace = new NamespaceBuilder()
			.withNewMetadata()
			.withName("test-ns")
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns")
			  .andReturn(200, namespace)
			  .once();

		// When
		k8sApiClient.createNamespace("test-ns");

		// Then
		assertThat(server.getLastRequest().getMethod()).isEqualTo("GET");
		assertThat(server.getLastRequest().getPath()).isEqualTo("/api/v1/namespaces/test-ns");
	}

	@Test
	void createNamespaceCreatesKubernetesNamespaceWhenConfigIsNull() throws InterruptedException {
		// Given
		k8sApiClient.setGopConfig(null);

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns")
			  .andReturn(404, "")
			  .once();

		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces")
			  .andReturn(
				  201, new NamespaceBuilder()
					  .withNewMetadata()
					  .withName("test-ns")
					  .endMetadata()
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createNamespace("test-ns");

		// Then
		Map<String, Object> requestBody = parseJson(server.getLastRequest().getUtf8Body());
		assertThat(requestBody.get("kind")).isEqualTo("Namespace");
		assertThat(((Map<String, Object>) requestBody.get("metadata")).get("name")).isEqualTo("test-ns");
	}

	@Test
	void createNamespaceDoesNotCreateOpenShiftProjectWhenNamespaceAlreadyExists() throws InterruptedException {
		// Given
		Config config = Config.fromMap(Map.of("application", Map.of("openshift", true)));
		k8sApiClient.setGopConfig(config);

		var namespace = new NamespaceBuilder()
			.withNewMetadata()
			.withName("existing-project")
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/existing-project")
			  .andReturn(200, namespace)
			  .once();

		// When
		k8sApiClient.createNamespace("existing-project");

		// Then
		assertThat(server.getLastRequest().getMethod()).isEqualTo("GET");
		assertThat(server.getLastRequest().getPath()).isEqualTo("/api/v1/namespaces/existing-project");
	}

	@Test
	void createNamespaceThrowsExceptionForInvalidName() {
		// When/Then
		var exception = assertThrows(IllegalArgumentException.class, () -> k8sApiClient.createNamespace(""));
		assertThat(exception.getMessage()).contains("Namespace name must be provided");
	}

	@Test
	void createNamespacesCreatesMultipleNamespaces() throws InterruptedException {
		// Given
		server.expect().get().withPath("/api/v1/namespaces/ns1").andReturn(404, "").once();
		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces")
			  .andReturn(201, new NamespaceBuilder().withNewMetadata().withName("ns1").endMetadata().build())
			  .once();
		server.expect().get().withPath("/api/v1/namespaces/ns2").andReturn(404, "").once();
		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces")
			  .andReturn(201, new NamespaceBuilder().withNewMetadata().withName("ns2").endMetadata().build())
			  .once();

		// When
		k8sApiClient.createNamespaces(List.of("ns1", "ns2"));

		// Then
		assertThat(server.getRequestCount()).isEqualTo(4);
		assertThat(server.takeRequest().getPath()).isEqualTo("/api/v1/namespaces/ns1");
		Map<String, Object> firstCreate = parseJson(server.takeRequest().getUtf8Body());
		assertThat(((Map<String, Object>) firstCreate.get("metadata")).get("name")).isEqualTo("ns1");
		assertThat(server.takeRequest().getPath()).isEqualTo("/api/v1/namespaces/ns2");
		Map<String, Object> secondCreate = parseJson(server.takeRequest().getUtf8Body());
		assertThat(((Map<String, Object>) secondCreate.get("metadata")).get("name")).isEqualTo("ns2");
	}

	@Test
	void namespaceExistsReturnsTrueForExistingNamespace() {
		// Given
		var namespace = new NamespaceBuilder()
			.withNewMetadata()
			.withName("test-ns")
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns")
			  .andReturn(200, namespace)
			  .once();

		// When
		boolean exists = k8sApiClient.namespaceExists("test-ns");

		// Then
		assertThat(exists).isTrue();
	}

	@Test
	void namespaceExistsReturnsFalseForNonExistingNamespace() {
		// Given
		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/non-existing")
			  .andReturn(404, "")
			  .once();

		// When
		boolean exists = k8sApiClient.namespaceExists("non-existing");

		// Then
		assertThat(exists).isFalse();
	}

	// ========================================
	// Secret Operations Tests
	// ========================================

	@Test
	void createSecretCreatesGenericSecret() throws InterruptedException {
		// Given
		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces/test-ns/secrets")
			  .andReturn(
				  201, new SecretBuilder()
					  .withNewMetadata()
					  .withName("my-secret")
					  .withNamespace("test-ns")
					  .endMetadata()
					  .withType("Opaque")
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createSecret(
			"Opaque", "my-secret", "test-ns",
			new Tuple("username", "admin"),
			new Tuple("password", "secret")
		);

		// Then
		var request = server.getLastRequest();
		Map<String, Object> body = parseJson(request.getUtf8Body());
		assertThat(request.getMethod()).isEqualTo("POST");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/test-ns/secrets");
		assertThat(body.get("type")).isEqualTo("Opaque");
		assertThat(((Map<String, Object>) body.get("metadata")).get("name")).isEqualTo("my-secret");
		assertThat(((Map<String, Object>) body.get("stringData")))
			.containsEntry("username", "admin")
			.containsEntry("password", "secret");
	}

	@Test
	void createSecretUpdatesAnExistingSecretWithoutDeletingIt() throws InterruptedException {
		var secret = new SecretBuilder()
			.withNewMetadata()
			.withName("my-secret")
			.withNamespace("test-ns")
			.endMetadata()
			.withType("Opaque")
			.build();

		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces/test-ns/secrets")
			  .andReturn(409, new StatusBuilder().withCode(409).build())
			  .once();
		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns/secrets/my-secret")
			  .andReturn(200, secret)
			  .once();
		server.expect()
			  .put()
			  .withPath("/api/v1/namespaces/test-ns/secrets/my-secret")
			  .andReturn(200, secret)
			  .once();

		k8sApiClient.createSecret("Opaque", "my-secret", "test-ns", new Tuple("username", "admin"));

		assertThat(server.getRequestCount()).isEqualTo(3);
		assertThat(server.takeRequest().getMethod()).isEqualTo("POST");
		assertThat(server.takeRequest().getMethod()).isEqualTo("GET");
		var updateRequest = server.takeRequest();
		assertThat(updateRequest.getMethod()).isEqualTo("PUT");
		assertThat(updateRequest.getPath()).isEqualTo("/api/v1/namespaces/test-ns/secrets/my-secret");
		assertThat(updateRequest.getUtf8Body()).contains("\"username\":\"admin\"");
	}

	@Test
	void createImagePullSecretCreatesDockerRegistrySecret() throws InterruptedException {
		// Given
		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces/default/secrets")
			  .andReturn(
				  201, new SecretBuilder()
					  .withNewMetadata()
					  .withName("my-registry")
					  .withNamespace("default")
					  .endMetadata()
					  .withType("kubernetes.io/dockerconfigjson")
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createImagePullSecret("my-registry", "", "docker.io", "user\"name", "pa\"ss");

		Map<String, Object> requestBody = parseJson(server.getLastRequest().getUtf8Body());
		Map<String, Object> dockerConfig = parseJson((String) ((Map<String, Object>) requestBody.get("stringData")).get(
			".dockerconfigjson"));
		assertThat(((Map<String, Object>) ((Map<String, Object>) dockerConfig.get("auths")).get("docker.io")).get(
			"username")).isEqualTo("user\"name");
		assertThat(((Map<String, Object>) ((Map<String, Object>) dockerConfig.get("auths")).get("docker.io")).get(
			"password")).isEqualTo("pa\"ss");
	}

	@Test
	void getArgoCDNamespacesSecretRetrievesSecretData() {
		// Given
		var secret = new SecretBuilder()
			.withNewMetadata()
			.withName("argocd-secret")
			.withNamespace("argocd")
			.endMetadata()
			.withData(Map.of(
				"namespaces",
				Base64.getEncoder().encodeToString("ns1,ns2".getBytes(StandardCharsets.UTF_8))
			))
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/argocd/secrets/argocd-secret")
			  .andReturn(200, secret)
			  .once();

		// When
		String data = k8sApiClient.getArgoCDNamespacesSecret("argocd-secret", "argocd");

		// Then
		assertThat(data).isEqualTo(Base64.getEncoder().encodeToString("ns1,ns2".getBytes(StandardCharsets.UTF_8)));
	}

	@Test
	void getCredentialsFromSecretExtractsUsernameAndPassword() {
		// Given
		var secret = new SecretBuilder()
			.withNewMetadata()
			.withName("my-secret")
			.withNamespace("test-ns")
			.endMetadata()
			.withData(Map.of(
				"username", Base64.getEncoder().encodeToString("admin".getBytes(StandardCharsets.UTF_8)),
				"password", Base64.getEncoder().encodeToString("secret123".getBytes(StandardCharsets.UTF_8))
			))
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns/secrets/my-secret")
			  .andReturn(200, secret)
			  .once();

		// When
		Credentials creds = k8sApiClient.getCredentialsFromSecret("my-secret", "test-ns");

		// Then
		assertThat(creds.getUsername()).isEqualTo("admin");
		assertThat(creds.getPassword()).isEqualTo("secret123");
	}

	@Test
	void getCredentialsFromSecretWithCredentialsObject() {
		// Given
		var inputCreds = new Credentials();
		inputCreds.setSecretName("my-secret");
		inputCreds.setSecretNamespace("test-ns");
		inputCreds.setUsernameKey("user");
		inputCreds.setPasswordKey("pass");

		var secret = new SecretBuilder()
			.withNewMetadata()
			.withName("my-secret")
			.withNamespace("test-ns")
			.endMetadata()
			.withData(Map.of(
				"user", Base64.getEncoder().encodeToString("testuser".getBytes(StandardCharsets.UTF_8)),
				"pass", Base64.getEncoder().encodeToString("testpass".getBytes(StandardCharsets.UTF_8))
			))
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns/secrets/my-secret")
			  .andReturn(200, secret)
			  .once();

		// When
		Credentials result = k8sApiClient.getCredentialsFromSecret(inputCreds);

		// Then
		assertThat(result.getUsername()).isEqualTo("testuser");
		assertThat(result.getPassword()).isEqualTo("testpass");
	}

	// ========================================
	// ConfigMap Operations Tests
	// ========================================

	@Test
	void createConfigMapFromFileCreatesConfigmap() throws IOException, InterruptedException {
		// Given
		Path testFile = tempDir.resolve("test.txt");
		Files.writeString(testFile, "test content");

		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces/default/configmaps")
			  .andReturn(
				  201, new ConfigMapBuilder()
					  .withNewMetadata()
					  .withName("my-config")
					  .withNamespace("default")
					  .endMetadata()
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createConfigMapFromFile("my-config", "", testFile.toString());

		// Then
		var request = server.getLastRequest();
		Map<String, Object> body = parseJson(request.getUtf8Body());
		assertThat(request.getMethod()).isEqualTo("POST");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/default/configmaps");
		assertThat(((Map<String, Object>) body.get("metadata")).get("name")).isEqualTo("my-config");
		assertThat(((Map<String, Object>) body.get("data"))).containsEntry("test.txt", "test content");
	}

	@Test
	void createConfigMapFromFileThrowsExceptionForNonExistingFile() {
		// When/Then
		var exception = assertThrows(
			RuntimeException.class,
			() -> k8sApiClient.createConfigMapFromFile("my-config", "", "/non/existing/file.txt")
		);
		assertThat(exception.getMessage()).contains("File not found");
	}

	@Test
	void getConfigMapRetrievesValueFromConfigmap() {
		// Given
		var configMap = new ConfigMapBuilder()
			.withNewMetadata()
			.withName("my-config")
			.withNamespace("test")
			.endMetadata()
			.withData(Map.of("key1", "value1", "key2", "value2"))
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test/configmaps/my-config")
			  .andReturn(200, configMap)
			  .once();

		// When
		String value = k8sApiClient.getConfigMap("my-config", "key1");

		// Then
		assertThat(value).isEqualTo("value1");
	}

	@Test
	void getConfigMapThrowsExceptionForNonExistingKey() {
		// Given
		var configMap = new ConfigMapBuilder()
			.withNewMetadata()
			.withName("my-config")
			.withNamespace("test")
			.endMetadata()
			.withData(Map.of("key1", "value1"))
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test/configmaps/my-config")
			  .andReturn(200, configMap)
			  .once();

		// When/Then
		var exception = assertThrows(
			RuntimeException.class,
			() -> k8sApiClient.getConfigMap("my-config", "non-existing-key")
		);
		assertThat(exception.getMessage()).contains("Could not fetch non-existing-key");
	}

	// ========================================
	// Resource Management Tests
	// ========================================

	@Test
	void applyYamlAppliesResourcesFromFile() throws IOException {
		// Given
		Path yamlFile = tempDir.resolve("test.yaml");
		Files.writeString(
			yamlFile, """
				apiVersion: v1
				kind: Namespace
				metadata:
				  name: test-ns
				"""
		);

		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces")
			  .andReturn(
				  201, new NamespaceBuilder()
					  .withNewMetadata()
					  .withName("test-ns")
					  .endMetadata()
					  .build()
			  )
			  .once();

		// When
		String result = k8sApiClient.applyYaml(yamlFile.toString());

		// Then
		assertThat(result).contains("Applied 1 resource(s)");
	}

	@Test
	void applyYamlUpdatesAnExistingConfigMap() throws IOException, InterruptedException {
		// Given
		Path yamlFile = tempDir.resolve("config-map.yaml");
		Files.writeString(
			yamlFile, """
				apiVersion: v1
				kind: ConfigMap
				metadata:
				  name: settings
				  namespace: test-ns
				data:
				  mode: new
				"""
		);

		ConfigMap existingConfigMap = new ConfigMapBuilder()
			.withNewMetadata()
			.withName("settings")
			.withNamespace("test-ns")
			.withResourceVersion("42")
			.endMetadata()
			.addToData("mode", "old")
			.build();
		ConfigMap updatedConfigMap = new ConfigMapBuilder(existingConfigMap).addToData("mode", "new").build();
		String collectionPath = "/api/v1/namespaces/test-ns/configmaps";
		String resourcePath = collectionPath + "/settings";
		server.expect().post().withPath(collectionPath)
			  .andReturn(409, new StatusBuilder().withCode(409).withReason("AlreadyExists").build()).once();
		server.expect().get().withPath(resourcePath).andReturn(200, existingConfigMap).once();
		server.expect().put().withPath(resourcePath).andReturn(200, updatedConfigMap).once();

		// When
		String result = k8sApiClient.applyYaml(yamlFile.toString());

		// Then
		assertThat(result).contains("Applied 1 resource(s)");
		assertThat(server.getRequestCount()).isEqualTo(3);
		assertThat(server.takeRequest().getMethod()).isEqualTo("POST");
		assertThat(server.takeRequest().getMethod()).isEqualTo("GET");
		assertThat(server.takeRequest()).satisfies(request -> {
			assertThat(request.getMethod()).isEqualTo("PUT");
			assertThat(request.getPath()).isEqualTo(resourcePath);
			assertThat(parseJson(request.getUtf8Body())).containsEntry("data", Map.of("mode", "new"));
		});
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void listsOnlyCrdsFromRequestedGroup(boolean empty) throws InterruptedException {
		// Given
		List<?> items = empty ? List.of() : List.of(
			Map.of("metadata", Map.of("name", WIDGET_CRD), "spec", Map.of("group", "example.com")),
			Map.of("metadata", Map.of("name", "widgets.other.io"), "spec", Map.of("group", "other.io")));
		server.expect().get().withPath(CRD_COLLECTION).andReturn(200, Map.of(
			"apiVersion", "apiextensions.k8s.io/v1", "kind", "CustomResourceDefinitionList",
			"metadata", Map.of("resourceVersion", "1"), "items", items)).once();

		// When / Then
		assertThat(k8sApiClient.listCrdsByGroup("example.com"))
			.extracting(definition -> definition.getMetadata().getName())
			.containsExactlyElementsOf(empty ? List.of() : List.of(WIDGET_CRD));
		takeRequest("GET", CRD_COLLECTION);
		assertThat(server.getRequestCount()).isOne();
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void rejectsPartialCrdList(boolean hasContinuation) throws InterruptedException {
		// Given
		server.expect().get().withPath(CRD_COLLECTION).andReturn(200, Map.of(
			"apiVersion", "apiextensions.k8s.io/v1", "kind", "CustomResourceDefinitionList",
			"metadata", hasContinuation ? Map.of("continue", "next-page") : Map.of("remainingItemCount", 1),
			"items", List.of())).once();

		// When / Then
		assertThat(assertThrows(IllegalStateException.class, () -> k8sApiClient.listCrdsByGroup("example.com")))
			.hasMessageContaining("Incomplete CRD list for group example.com");
		takeRequest("GET", CRD_COLLECTION);
		assertThat(server.getRequestCount()).isOne();
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"",
		"{}",
		"null",
		"[]",
		"{invalid",
		"{\"kind\":\"CustomResourceDefinitionList\",\"metadata\":{},\"items\":[]}",
		"{\"apiVersion\":\"apiextensions.k8s.io/v1\",\"metadata\":{},\"items\":[]}",
		"{\"apiVersion\":\"apiextensions.k8s.io/v1\",\"kind\":\"CustomResourceDefinitionList\",\"items\":[]}",
		"{\"apiVersion\":\"apiextensions.k8s.io/v1\",\"kind\":\"Status\",\"metadata\":{},\"items\":[]}"
	})
	void rejectsInvalidCrdListEnvelope(String response) throws InterruptedException {
		assertInvalidCrdListResponse(response);
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"",
		",\"items\":null",
		",\"items\":{}",
		",\"items\":\"invalid\"",
		",\"items\":[null]",
		",\"items\":[{}]",
		",\"items\":[{\"metadata\":{\"name\":\"widgets\"},\"spec\":{}}]"
	})
	void rejectsMissingOrUnreadableCrdItems(String items) throws InterruptedException {
		assertInvalidCrdListResponse("""
			{"apiVersion":"apiextensions.k8s.io/v1","kind":"CustomResourceDefinitionList","metadata":{"resourceVersion":"1"}%s}
			""".formatted(items));
	}

	private void assertInvalidCrdListResponse(String response) throws InterruptedException {
		// Given
		server.expect().get().withPath(CRD_COLLECTION).andReturn(200, response).once();

		// When / Then
		assertThat(assertThrows(IllegalStateException.class, () -> k8sApiClient.listCrdsByGroup("example.com")))
			.hasMessageContaining("example.com");
		takeRequest("GET", CRD_COLLECTION);
		assertThat(server.getRequestCount()).isOne();
	}

	@ParameterizedTest
	@CsvSource({"403,Forbidden", "400,BadRequest"})
	void preservesCrdListApiError(int code, String reason) throws InterruptedException {
		// Given
		server.expect().get().withPath(CRD_COLLECTION).andReturn(code, errorStatus(code, reason)).once();

		// When / Then
		assertThat(assertThrows(IllegalStateException.class, () -> k8sApiClient.listCrdsByGroup("example.com")))
			.hasMessageContaining("list customresourcedefinitions.apiextensions.k8s.io for group example.com")
			.hasMessageContaining(reason)
			.hasCauseInstanceOf(KubernetesClientException.class);
		takeRequest("GET", CRD_COLLECTION);
		assertThat(server.getRequestCount()).isOne();
	}

	@Test
	void createMissingCrdsAndWaitCreatesAnAbsentCrdAndPollsUntilEstablished() throws IOException, InterruptedException {
		// Given
		Path yamlFile = Files.writeString(tempDir.resolve("widgets.yaml"), crdManifest(WIDGET_CRD));
		Map<String, Object> pending = crdResponse(WIDGET_CRD, "False");
		expectMissingCrd(WIDGET_CRD_PATH);
		server.expect().post().withPath(CRD_COLLECTION).andReturn(201, pending).once();
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, pending).once();
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, crdResponse(WIDGET_CRD, "True")).once();

		// When
		assertThat(k8sApiClient.createMissingCrdsAndWait(yamlFile.toString())).isTrue();

		// Then
		assertThat(server.getRequestCount()).isEqualTo(4);
		takeRequest("GET", WIDGET_CRD_PATH);
		Map<String, Object> createdCrd = parseJson(takeRequest("POST", CRD_COLLECTION).getUtf8Body());
		assertThat(createdCrd).containsEntry("kind", "CustomResourceDefinition");
		assertThat((Map<String, Object>) createdCrd.get("metadata")).containsEntry("name", WIDGET_CRD);
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("GET", WIDGET_CRD_PATH);
	}

	@Test
	void createMissingCrdsAndWaitReusesAnExistingCrdWithDifferentSpecAndMetadata()
		throws IOException, InterruptedException {
		// Given
		Path yamlFile = Files.writeString(tempDir.resolve("widgets.yaml"), crdManifest(WIDGET_CRD));
		Map<String, Object> existing = crdResponse(WIDGET_CRD, "False");
		Map<String, Object> established = crdResponse(WIDGET_CRD, "True");
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, existing).times(2);
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, established).times(3);

		// When
		assertThat(k8sApiClient.createMissingCrdsAndWait(yamlFile.toString())).isFalse();
		assertThat(k8sApiClient.createMissingCrdsAndWait(yamlFile.toString())).isFalse();

		// Then
		assertThat(server.getRequestCount()).isEqualTo(5);
		for (int lookup = 0; lookup < 5; lookup++) {
			takeRequest("GET", WIDGET_CRD_PATH);
		}
	}

	@Test
	void createMissingCrdsAndWaitCreatesOnlyTheMissingCrdFromMixedRemoteBundle() throws InterruptedException {
		// Given
		String bundlePath = "/crd-bundle.yaml";
		String bundle = String.join("---\n", crdManifest(WIDGET_CRD), ADMISSION_POLICY, crdManifest(GADGET_CRD));
		DefaultMockServer manifestServer = new DefaultMockServer(false);
		manifestServer.expect().get().withPath(bundlePath).andReturn(200, bundle).once();
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, crdResponse(WIDGET_CRD, "True")).times(2);
		expectMissingCrd(GADGET_CRD_PATH);
		Map<String, Object> created = crdResponse(GADGET_CRD, "True");
		server.expect().post().withPath(CRD_COLLECTION).andReturn(201, created).once();
		server.expect().get().withPath(GADGET_CRD_PATH).andReturn(200, created).once();

		manifestServer.start();
		try {
			k8sApiClient.createMissingCrdsAndWait(manifestServer.url(bundlePath));
		} finally {
			manifestServer.shutdown();
		}

		assertThat(manifestServer.getRequestCount()).isEqualTo(1);
		assertThat(server.getRequestCount()).isEqualTo(5);
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("GET", GADGET_CRD_PATH);
		Map<String, Object> createdCrd = parseJson(takeRequest("POST", CRD_COLLECTION).getUtf8Body());
		assertThat(createdCrd).containsEntry("kind", "CustomResourceDefinition");
		assertThat((Map<String, Object>) createdCrd.get("metadata")).containsEntry("name", GADGET_CRD);
		takeRequest("GET", GADGET_CRD_PATH);
	}

	@Test
	void createMissingCrdsAndWaitRereadsAfterAlreadyExistsAndWaitsForEstablished()
		throws IOException, InterruptedException {
		// Given
		Path yamlFile = Files.writeString(tempDir.resolve("widgets.yaml"), crdManifest(WIDGET_CRD));
		expectMissingCrd(WIDGET_CRD_PATH);
		server.expect()
			  .post()
			  .withPath(CRD_COLLECTION)
			  .andReturn(409, errorStatus(409, "AlreadyExists"))
			  .once();
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, crdResponse(WIDGET_CRD, "False")).times(2);
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, crdResponse(WIDGET_CRD, "True")).once();

		// When
		assertThat(k8sApiClient.createMissingCrdsAndWait(yamlFile.toString())).isFalse();

		// Then
		assertThat(server.getRequestCount()).isEqualTo(5);
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("POST", CRD_COLLECTION);
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("GET", WIDGET_CRD_PATH);
	}

	@Test
	void createMissingCrdsAndWaitFailsIfCrdIsStillMissingAfterAlreadyExists() throws IOException, InterruptedException {
		// Given
		Path yamlFile = Files.writeString(tempDir.resolve("widgets.yaml"), crdManifest(WIDGET_CRD));
		expectMissingCrd(WIDGET_CRD_PATH);
		server.expect()
			  .post()
			  .withPath(CRD_COLLECTION)
			  .andReturn(409, errorStatus(409, "AlreadyExists"))
			  .once();
		expectMissingCrd(WIDGET_CRD_PATH);

		String yamlLocation = yamlFile.toString();

		// When / Then
		IllegalStateException exception = assertThrows(
			IllegalStateException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation)
		);
		assertThat(exception).hasMessageContaining(WIDGET_CRD).hasMessageContaining("not found after CREATE");
		assertThat(exception.getCause()).isInstanceOfSatisfying(
			KubernetesClientException.class,
			cause -> assertThat(cause.getCode()).isEqualTo(409)
		);
		assertThat(server.getRequestCount()).isEqualTo(3);
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("POST", CRD_COLLECTION);
		takeRequest("GET", WIDGET_CRD_PATH);
	}

	@ParameterizedTest
	@CsvSource({"403, Forbidden", "401, Unauthorized"})
	void createMissingCrdsAndWaitDoesNotCreateAfterAnAccessError(int code, String reason)
		throws IOException, InterruptedException {
		// Given
		Path yamlFile = Files.writeString(tempDir.resolve("widgets.yaml"), crdManifest(WIDGET_CRD));
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(code, errorStatus(code, reason)).once();

		String yamlLocation = yamlFile.toString();

		// When / Then
		IllegalStateException exception = assertThrows(
			IllegalStateException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation)
		);
		assertCrdApiError(exception, "check whether it exists", code, reason);
		assertThat(server.getRequestCount()).isEqualTo(1);
		takeRequest("GET", WIDGET_CRD_PATH);
	}

	@ParameterizedTest
	@CsvSource({"409, Conflict", "422, Invalid"})
	void createMissingCrdsAndWaitFailsWithoutFallbackOnOtherCreateErrors(int code, String reason)
		throws IOException, InterruptedException {
		// Given
		Path yamlFile = Files.writeString(tempDir.resolve("widgets.yaml"), crdManifest(WIDGET_CRD));
		expectMissingCrd(WIDGET_CRD_PATH);
		server.expect().post().withPath(CRD_COLLECTION).andReturn(code, errorStatus(code, reason)).once();

		String yamlLocation = yamlFile.toString();

		// When / Then
		IllegalStateException exception = assertThrows(
			IllegalStateException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation)
		);
		assertCrdApiError(exception, "create CRD", code, reason);
		assertThat(server.getRequestCount()).isEqualTo(2);
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("POST", CRD_COLLECTION);
	}

	@Test
	void createMissingCrdsAndWaitReportsForbiddenWhilePollingInsteadOfTimingOut()
		throws IOException, InterruptedException {
		// Given
		Path yamlFile = Files.writeString(tempDir.resolve("widgets.yaml"), crdManifest(WIDGET_CRD));
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, crdResponse(WIDGET_CRD, "False")).once();
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(403, errorStatus(403, "Forbidden")).once();

		String yamlLocation = yamlFile.toString();

		// When / Then
		IllegalStateException exception = assertThrows(
			IllegalStateException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation)
		);
		assertCrdApiError(exception, "check Established=True", 403, "Forbidden");
		assertThat(server.getRequestCount()).isEqualTo(2);
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("GET", WIDGET_CRD_PATH);
	}

	@Test
	void createMissingCrdsAndWaitTimesOutWhenEstablishedRemainsFalse() throws IOException, InterruptedException {
		// Given
		Path yamlFile = Files.writeString(tempDir.resolve("widgets.yaml"), crdManifest(WIDGET_CRD));
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, crdResponse(WIDGET_CRD, "False")).times(4);

		String yamlLocation = yamlFile.toString();

		// When / Then
		IllegalStateException exception = assertThrows(
			IllegalStateException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation)
		);
		assertThat(exception).hasMessage("CRD widgets.example.com did not become Established after 3 checks");
		assertThat(server.getRequestCount()).isEqualTo(4);
		for (int lookup = 0; lookup < 4; lookup++) {
			takeRequest("GET", WIDGET_CRD_PATH);
		}
	}

	@Test
	void createMissingCrdsAndWaitValidatesAllDirectoryFilesBeforeCreatingCrds() throws IOException {
		// Given
		Files.writeString(tempDir.resolve("01-widgets.yaml"), crdManifest(WIDGET_CRD));
		Path nested = Files.createDirectory(tempDir.resolve("nested"));
		String betaCrd = crdManifest(GADGET_CRD).replace("apiextensions.k8s.io/v1", "apiextensions.k8s.io/v1beta1");
		Path invalidFile = Files.writeString(
			nested.resolve("02-bundle.yml"),
			String.join("---\n", ADMISSION_POLICY, betaCrd)
		);

		String yamlLocation = tempDir.toString();

		// When / Then
		IllegalArgumentException exception = assertThrows(
			IllegalArgumentException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation)
		);
		assertThat(exception)
			.hasMessageContaining(invalidFile.toString())
			.hasMessageContaining("apiextensions.k8s.io/v1beta1 CustomResourceDefinition");
		assertThat(server.getRequestCount()).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = {ADMISSION_POLICY, ""})
	void createMissingCrdsAndWaitRejectsBundleWithoutCrds(String bundle) throws IOException {
		// Given
		Path yamlFile = Files.writeString(tempDir.resolve("bundle.yaml"), bundle);

		String yamlLocation = yamlFile.toString();

		// When / Then
		IllegalArgumentException exception = assertThrows(
			IllegalArgumentException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation)
		);
		assertThat(exception).hasMessageContaining("No CRDs found").hasMessageContaining(yamlFile.toString());
		assertThat(server.getRequestCount()).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "  ", "widgets/invalid"})
	void createMissingCrdsAndWaitRejectsInvalidNamesBeforeWritingAnyDocument(String name) throws IOException {
		// Given
		Path yamlFile = Files.writeString(
			tempDir.resolve("bundle.yaml"),
			crdManifest(WIDGET_CRD) + "---\n" + crdManifest("'" + name + "'")
		);

		String yamlLocation = yamlFile.toString();

		// When / Then
		IllegalArgumentException exception = assertThrows(
			IllegalArgumentException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation)
		);
		assertThat(exception).hasMessageContaining("Invalid CRD name").hasMessageContaining(yamlFile.toString());
		assertThat(server.getRequestCount()).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = {"widgets..example.com", "-widgets.example.com", "widgets-.example.com", "widgets.exa_mple.com"})
	void rejectsCrdNamesWithInvalidDnsSyntax(String name) throws IOException {
		Path yamlFile = Files.writeString(
			tempDir.resolve("invalid-crd.yaml"),
			crdManifest(WIDGET_CRD).replace("name: " + WIDGET_CRD, "name: " + name)
		);
		String yamlLocation = yamlFile.toString();

		IllegalArgumentException exception = assertThrows(
			IllegalArgumentException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation),
			"Invalid CRD names must be rejected"
		);
		assertThat(exception)
			.as("Invalid CRD names should be reported in the error message")
			.hasMessage("Invalid CRD name '%s' in %s".formatted(name, yamlFile));
		assertThat(server.getRequestCount())
			.as("Invalid CRD names must be rejected before calling the Kubernetes API")
			.isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = {"different.example.com", "gadgets.other.example"})
	void createMissingCrdsAndWaitRejectsNameThatDoesNotMatchSpecBeforeWritingAnyDocument(String name)
		throws IOException {
		// Given
		String mismatchedCrd = crdManifest(GADGET_CRD).replace("name: " + GADGET_CRD, "name: " + name);
		Path yamlFile = Files.writeString(
			tempDir.resolve("bundle.yaml"),
			crdManifest(WIDGET_CRD) + "---\n" + mismatchedCrd
		);

		String yamlLocation = yamlFile.toString();

		// When / Then
		IllegalArgumentException exception = assertThrows(
			IllegalArgumentException.class,
			() -> k8sApiClient.createMissingCrdsAndWait(yamlLocation)
		);
		assertThat(exception)
			.hasMessageContaining("Invalid CRD name '" + name + "'")
			.hasMessageContaining(yamlFile.toString())
			.hasMessageContaining("expected '" + GADGET_CRD + "' from spec.names.plural and spec.group");
		assertThat(server.getRequestCount()).isZero();
	}

	@Test
	void fabric8GetReturnsNullForBothJsonNullAndNotFound() throws InterruptedException {
		// Given
		var resource = client.apiextensions().v1().customResourceDefinitions().withName(WIDGET_CRD);
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, "null").once();
		expectMissingCrd(WIDGET_CRD_PATH);

		// When / Then
		assertThat(resource.get()).isNull();
		assertThat(resource.get()).isNull();
		takeRequest("GET", WIDGET_CRD_PATH);
		takeRequest("GET", WIDGET_CRD_PATH);
	}

	@ParameterizedTest
	@ValueSource(strings = {"null", "", "{}"})
	void invalidCrdGetStopsBeforeCreate(String response) throws Exception {
		// Given
		Path file = Files.writeString(tempDir.resolve("crd.yaml"), crdManifest(WIDGET_CRD));
		server.expect().get().withPath(WIDGET_CRD_PATH).andReturn(200, response).once();
		String source = file.toString();

		// When / Then
		assertThat(assertThrows(IllegalStateException.class, () -> k8sApiClient.createMissingCrdsAndWait(source)))
			.hasMessageContaining(WIDGET_CRD);
		assertThat(server.getRequestCount()).isOne();
		takeRequest("GET", WIDGET_CRD_PATH);
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void distinguishesExplicitCrdTypeMetadataFromFabric8Defaults(boolean explicit) throws Exception {
		// Given
		Map<String, String> item = explicit ? Map.of("kind", "Other", "apiVersion", "other/v2") : Map.of();
		server.expect().get().withPath(CRD_COLLECTION).andReturn(200, Map.of(
			"kind", "CustomResourceDefinitionList", "apiVersion", "apiextensions.k8s.io/v1",
			"metadata", Map.of(), "items", List.of(item))).once();

		// When
		var definition = client.apiextensions().v1().customResourceDefinitions().list().getItems().getFirst();

		// Then
		assertThat(definition.getKind()).isEqualTo(explicit ? "Other" : "CustomResourceDefinition");
		assertThat(definition.getApiVersion()).isEqualTo(explicit ? "other/v2" : "apiextensions.k8s.io/v1");
		takeRequest("GET", CRD_COLLECTION);
	}

	@ParameterizedTest
	@CsvSource({"Other,apiextensions.k8s.io/v1", "CustomResourceDefinition,other/v2"})
	void rejectsContradictoryItemTypesBeforeFilteringTheGroup(String kind, String apiVersion) throws Exception {
		// Given
		Map<String, Object> item = Map.of("kind", kind, "apiVersion", apiVersion,
			"metadata", Map.of("name", WIDGET_CRD), "spec", Map.of("group", "example.com"));
		server.expect().get().withPath(CRD_COLLECTION).andReturn(200, Map.of(
			"kind", "CustomResourceDefinitionList", "apiVersion", "apiextensions.k8s.io/v1",
			"metadata", Map.of(), "items", List.of(item))).once();

		// When / Then
		assertThat(assertThrows(IllegalStateException.class, () -> k8sApiClient.listCrdsByGroup("other.io")))
			.hasMessageContaining("Incomplete CRD");
		assertThat(server.getRequestCount()).isOne();
		takeRequest("GET", CRD_COLLECTION);
	}

	@Test
	void reportsTheUnreadableYamlSource() {
		// Given
		String missing = tempDir.resolve("missing.yaml").toString();

		// When / Then
		assertThat(assertThrows(java.io.UncheckedIOException.class, () -> k8sApiClient.readYamlResources(missing)))
			.hasMessageContaining(missing);
	}

	private void expectMissingCrd(String path) {
		server.expect().get().withPath(path).andReturn(404, errorStatus(404, "NotFound")).once();
	}

	private static Status errorStatus(int code, String reason) {
		return new StatusBuilder()
			.withCode(code)
			.withReason(reason)
			.withStatus("Failure")
			.withMessage(reason)
			.build();
	}

	private RecordedRequest takeRequest(String method, String path) throws InterruptedException {
		RecordedRequest request = server.takeRequest();
		assertThat(request.getMethod()).isEqualTo(method);
		assertThat(request.getPath()).isEqualTo(path);
		return request;
	}

	private static void assertCrdApiError(IllegalStateException exception, String operation, int code, String reason) {
		assertThat(exception)
			.hasMessageContaining(WIDGET_CRD)
			.hasMessageContaining(operation)
			.hasMessageContaining(reason);
		assertThat(exception.getCause()).isInstanceOfSatisfying(
			KubernetesClientException.class,
			cause -> assertThat(cause.getCode()).isEqualTo(code)
		);
	}

	private static String crdManifest(String name) {
		return """
			apiVersion: apiextensions.k8s.io/v1
			kind: CustomResourceDefinition
			metadata:
			  name: %s
			  labels:
			    owner: gop
			spec:
			  group: example.com
			  scope: Namespaced
			  names:
			    plural: %s
			    kind: Example
			  versions:
			    - name: v1
			      served: true
			      storage: true
			      schema:
			        openAPIV3Schema:
			          type: object
			""".formatted(name, name.split("\\.", 2)[0]);
	}

	private static Map<String, Object> crdResponse(String name, String established) {
		return Map.of(
			"apiVersion", "apiextensions.k8s.io/v1",
			"kind", "CustomResourceDefinition",
			"metadata", Map.of("name", name, "labels", Map.of("owner", "platform")),
			"spec", Map.of("scope", "Cluster"),
			"status", Map.of("conditions", List.of(Map.of("type", "Established", "status", established)))
		);
	}

	@Test
	void applyYamlAppliesGenericKubernetesResourceViaDiscovery() throws IOException {
		// Given
		Path yamlFile = tempDir.resolve("app-project.yaml");
		Files.writeString(
			yamlFile, """
				apiVersion: argoproj.io/v1alpha1
				kind: AppProject
				metadata:
				  name: argocd
				  namespace: argocd
				spec:
				  description: AppProject for ArgoCD-specific applications.
				"""
		);

		expectAppProjectDiscovery();

		GenericKubernetesResource appProject = new GenericKubernetesResourceBuilder()
			.withApiVersion("argoproj.io/v1alpha1")
			.withKind("AppProject")
			.withNewMetadata()
			.withName("argocd")
			.withNamespace("argocd")
			.endMetadata()
			.addToAdditionalProperties(
				"spec", Map.of("description", "AppProject for ArgoCD-specific applications.")
			)
			.build();

		AtomicBoolean appProjectWasApplied = new AtomicBoolean(false);
		server.expect()
			  .post()
			  .withPath("/apis/argoproj.io/v1alpha1/namespaces/argocd/appprojects")
			  .andReply(
				  201, request -> {
					  appProjectWasApplied.set(true);
					  return appProject;
				  }
			  )
			  .once();

		// When
		String result = k8sApiClient.applyYaml(yamlFile.toString());

		// Then
		assertThat(result).contains("Applied 1 resource(s)");
		assertThat(appProjectWasApplied.get()).isTrue();
	}

	@Test
	void applyYamlUpdatesAnExistingAppProjectViaDiscovery() throws IOException, InterruptedException {
		// Given
		Path yamlFile = tempDir.resolve("app-project.yaml");
		Files.writeString(
			yamlFile, """
				apiVersion: argoproj.io/v1alpha1
				kind: AppProject
				metadata:
				  name: argocd
				  namespace: argocd
				spec:
				  description: Updated project
				"""
		);

		GenericKubernetesResource existingAppProject = new GenericKubernetesResourceBuilder()
			.withApiVersion("argoproj.io/v1alpha1")
			.withKind("AppProject")
			.withNewMetadata()
			.withName("argocd")
			.withNamespace("argocd")
			.withResourceVersion("42")
			.endMetadata()
			.addToAdditionalProperties("spec", Map.of("description", "Original project"))
			.build();
		GenericKubernetesResource updatedAppProject = new GenericKubernetesResourceBuilder(existingAppProject)
			.addToAdditionalProperties("spec", Map.of("description", "Updated project"))
			.build();
		String collectionPath = "/apis/argoproj.io/v1alpha1/namespaces/argocd/appprojects";
		String resourcePath = collectionPath + "/argocd";
		expectAppProjectDiscovery();
		server.expect().post().withPath(collectionPath)
			  .andReturn(409, new StatusBuilder().withCode(409).withReason("AlreadyExists").build()).once();
		server.expect().get().withPath(resourcePath).andReturn(200, existingAppProject).once();
		server.expect().put().withPath(resourcePath).andReturn(200, updatedAppProject).once();

		// When
		String result = k8sApiClient.applyYaml(yamlFile.toString());

		// Then
		assertThat(result).contains("Applied 1 resource(s)");
		assertThat(server.getRequestCount()).isEqualTo(5);
		assertThat(server.takeRequest().getPath()).isEqualTo("/apis");
		assertThat(server.takeRequest().getPath()).isEqualTo("/apis/argoproj.io/v1alpha1");
		assertThat(server.takeRequest().getMethod()).isEqualTo("POST");
		assertThat(server.takeRequest().getMethod()).isEqualTo("GET");
		assertThat(server.takeRequest()).satisfies(request -> {
			assertThat(request.getMethod()).isEqualTo("PUT");
			assertThat(request.getPath()).isEqualTo(resourcePath);
			assertThat(parseJson(request.getUtf8Body()))
				.containsEntry("spec", Map.of("description", "Updated project"));
		});
	}

	private void expectAppProjectDiscovery() {
		server.expect()
			  .get()
			  .withPath("/apis")
			  .andReturn(
				  200, Map.of(
					  "groups", List.of(Map.of(
						  "name", "argoproj.io",
						  "preferredVersion", Map.of("version", "v1alpha1"),
						  "versions", List.of(Map.of("version", "v1alpha1"))
					  ))
				  )
			  )
			  .once();

		server.expect()
			  .get()
			  .withPath("/apis/argoproj.io/v1alpha1")
			  .andReturn(
				  200, Map.of(
					  "resources", List.of(Map.of(
						  "name", "appprojects",
						  "singularName", "appproject",
						  "namespaced", true,
						  "kind", "AppProject",
						  "shortNames", List.of()
					  ))
				  )
			  )
			  .once();
	}

	@Test
	void applyYamlFallsBackToCrdWhenDiscoveryDoesNotExposeGenericResource() throws IOException {
		// Given
		Path yamlFile = tempDir.resolve("app-project-crd-fallback.yaml");
		Files.writeString(
			yamlFile, """
				apiVersion: argoproj.io/v1alpha1
				kind: AppProject
				metadata:
				  name: argocd
				  namespace: argocd
				spec:
				  description: AppProject for ArgoCD-specific applications.
				"""
		);

		server.expect()
			  .get()
			  .withPath("/apis")
			  .andReturn(200, Map.of("groups", List.of()))
			  .once();

		server.expect()
			  .get()
			  .withPath("/apis/apiextensions.k8s.io/v1/customresourcedefinitions")
			  .andReturn(
				  200, Map.of(
					  "apiVersion", "apiextensions.k8s.io/v1",
					  "kind", "CustomResourceDefinitionList",
					  "items", List.of(Map.of(
						  "apiVersion", "apiextensions.k8s.io/v1",
						  "kind", "CustomResourceDefinition",
						  "metadata", Map.of("name", "appprojects.argoproj.io"),
						  "spec", Map.of(
							  "group", "argoproj.io",
							  "scope", "Namespaced",
							  "names", Map.of(
								  "kind", "AppProject",
								  "plural", "appprojects",
								  "singular", "appproject"
							  ),
							  "versions", List.of(Map.of(
								  "name", "v1alpha1",
								  "served", true,
								  "storage", true
							  ))
						  )
					  ))
				  )
			  )
			  .once();

		GenericKubernetesResource appProject = new GenericKubernetesResourceBuilder()
			.withApiVersion("argoproj.io/v1alpha1")
			.withKind("AppProject")
			.withNewMetadata()
			.withName("argocd")
			.withNamespace("argocd")
			.endMetadata()
			.addToAdditionalProperties(
				"spec", Map.of("description", "AppProject for ArgoCD-specific applications.")
			)
			.build();

		AtomicBoolean appProjectWasApplied = new AtomicBoolean(false);
		server.expect()
			  .post()
			  .withPath("/apis/argoproj.io/v1alpha1/namespaces/argocd/appprojects")
			  .andReply(
				  201, request -> {
					  appProjectWasApplied.set(true);
					  return appProject;
				  }
			  )
			  .once();

		// When
		String result = k8sApiClient.applyYaml(yamlFile.toString());

		// Then
		assertThat(result).contains("Applied 1 resource(s)");
		assertThat(appProjectWasApplied.get()).isTrue();
	}

	@Test
	void applyYamlThrowsExceptionForNonExistingFileOrDirectory() {
		// When/Then
		var exception = assertThrows(RuntimeException.class, () -> k8sApiClient.applyYaml("/non/existing/file.yaml"));

		assertThat(exception.getMessage()).contains("File or directory not found");
		assertThat(exception.getMessage()).contains("/non/existing/file.yaml");
	}

	@Test
	void labelAddsLabelsToResource() throws InterruptedException {
		// Given
		var pod = new PodBuilder()
			.withNewMetadata()
			.withName("test-pod")
			.withNamespace("default")
			.withLabels(Map.of("existing", "label"))
			.endMetadata()
			.build();

		server.expect().get().withPath("/api/v1/namespaces/default/pods/test-pod").andReturn(200, pod).once();
		server.expect().get().withPath("/api/v1/namespaces/default/pods/test-pod").andReturn(200, pod).once();
		server.expect().patch().withPath("/api/v1/namespaces/default/pods/test-pod").andReturn(200, pod).once();

		// When
		k8sApiClient.label(
			"pod", "test-pod", "default",
			new Tuple("app", "myapp"),
			new Tuple("version", "1.0")
		);

		// Then
		var request = server.getLastRequest();
		assertThat(request.getMethod()).isEqualTo("PATCH");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/default/pods/test-pod");
		assertThat(parseJsonList(request.getUtf8Body())).containsExactlyInAnyOrder(
			Map.of("op", "add", "path", "/metadata/labels/app", "value", "myapp"),
			Map.of("op", "add", "path", "/metadata/labels/version", "value", "1.0")
		);
	}

	@Test
	void removeLabelsFromAllNodesRemovesLabelsFromEachNode() throws InterruptedException {
		// Given
		var firstNode = new NodeBuilder()
			.withNewMetadata()
			.withName("node-1")
			.withLabels(Map.of("node", "jenkins", "keep", "value"))
			.endMetadata()
			.build();
		var secondNode = new NodeBuilder()
			.withNewMetadata()
			.withName("node-2")
			.withLabels(Map.of("node", "jenkins", "keep", "value"))
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/nodes")
			  .andReturn(200, new NodeListBuilder().withItems(firstNode, secondNode).build())
			  .once();
		server.expect().get().withPath("/api/v1/nodes/node-1").andReturn(200, firstNode).times(2);
		server.expect().patch().withPath("/api/v1/nodes/node-1").andReturn(200, firstNode).once();
		server.expect().get().withPath("/api/v1/nodes/node-2").andReturn(200, secondNode).times(2);
		server.expect().patch().withPath("/api/v1/nodes/node-2").andReturn(200, secondNode).once();

		// When
		k8sApiClient.removeLabelsFromAllNodes("node");

		// Then
		assertThat(server.getRequestCount()).isEqualTo(7);
		assertThat(server.takeRequest().getPath()).isEqualTo("/api/v1/nodes");
		assertThat(server.takeRequest().getPath()).isEqualTo("/api/v1/nodes/node-1");
		assertThat(server.takeRequest().getPath()).isEqualTo("/api/v1/nodes/node-1");
		assertThat(parseJsonList(server.takeRequest().getUtf8Body())).containsExactly(
			Map.of("op", "remove", "path", "/metadata/labels/node")
		);
		assertThat(server.takeRequest().getPath()).isEqualTo("/api/v1/nodes/node-2");
		assertThat(server.takeRequest().getPath()).isEqualTo("/api/v1/nodes/node-2");
		assertThat(parseJsonList(server.takeRequest().getUtf8Body())).containsExactly(
			Map.of("op", "remove", "path", "/metadata/labels/node")
		);
	}

	@Test
	void patchPatchesResourceWithStrategicMerge() throws InterruptedException {
		// Given
		var pod = new PodBuilder()
			.withNewMetadata()
			.withName("test-pod")
			.withNamespace("default")
			.endMetadata()
			.build();

		server.expect().get().withPath("/api/v1/namespaces/default/pods/test-pod").andReturn(200, pod).once();
		server.expect().patch().withPath("/api/v1/namespaces/default/pods/test-pod").andReturn(200, pod).once();

		// When
		k8sApiClient.patch(
			"pod", "test-pod", "default", "strategic", Map.of(
				"metadata", Map.of("labels", Map.of("new", "label")))
		);

		// Then
		var request = server.getLastRequest();
		Map<String, Object> body = parseJson(request.getUtf8Body());
		assertThat(request.getMethod()).isEqualTo("PATCH");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/default/pods/test-pod");
		assertThat((Map<String, Object>) ((Map<String, Object>) body.get("metadata")).get("labels"))
			.containsEntry("new", "label");
	}

	@Test
	void patchRejectsAnUnknownPatchType() {
		var exception = assertThrows(
			IllegalArgumentException.class,
			() -> k8sApiClient.patch("pod", "test-pod", "default", "unknown", Map.of())
		);

		assertThat(exception.getMessage()).isEqualTo("Unsupported patch type: unknown");
	}

	@Test
	void deleteRemovesResourcesByLabelSelector() throws InterruptedException {
		// Given
		server.expect()
			  .delete()
			  .withPath("/api/v1/namespaces/test-ns/pods?labelSelector=app%3Dmyapp")
			  .andReturn(200, new StatusBuilder().build())
			  .once();

		// When
		k8sApiClient.delete("pod", "test-ns", new Tuple("app", "myapp"));

		// Then
		var request = server.getLastRequest();
		assertThat(request.getMethod()).isEqualTo("DELETE");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/test-ns/pods?labelSelector=app%3Dmyapp");
	}

	@Test
	void deleteWithoutSelectorsRemovesAllResourcesOfTheType() throws InterruptedException {
		server.expect()
			  .delete()
			  .withPath("/api/v1/namespaces/test-ns/pods")
			  .andReturn(200, new StatusBuilder().build())
			  .once();

		k8sApiClient.delete("pod", "test-ns");

		var request = server.getLastRequest();
		assertThat(request.getMethod()).isEqualTo("DELETE");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/test-ns/pods");
	}

	@Test
	void deleteRemovesSpecificResourceByName() throws InterruptedException {
		// Given
		server.expect()
			  .delete()
			  .withPath("/api/v1/namespaces/test-ns/pods/test-pod")
			  .andReturn(200, new StatusBuilder().build())
			  .once();

		// When
		k8sApiClient.delete("pod", "test-ns", "test-pod");

		// Then
		var request = server.getLastRequest();
		assertThat(request.getMethod()).isEqualTo("DELETE");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/test-ns/pods/test-pod");
	}

	@Test
	void runTemporaryPodReturnsLogsAndRemovesPod() throws InterruptedException {
		// Given
		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces/jenkins/pods")
			  .andReturn(
				  201, new PodBuilder()
					  .withNewMetadata()
					  .withName("gid-pod")
					  .endMetadata()
					  .build()
			  )
			  .once();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/jenkins/pods/gid-pod")
			  .andReturn(
				  200, new PodBuilder()
					  .withNewMetadata()
					  .withName("gid-pod")
					  .endMetadata()
					  .withNewStatus()
					  .withPhase("Succeeded")
					  .endStatus()
					  .build()
			  )
			  .once();

		var succeededPod = new PodBuilder()
			.withNewMetadata()
			.withName("gid-pod")
			.endMetadata()
			.withNewStatus()
			.withPhase("Succeeded")
			.endStatus()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/jenkins/pods?fieldSelector=metadata.name%3Dgid-pod")
			  .andReturn(200, new PodListBuilder().withItems(succeededPod).build())
			  .once();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/jenkins/pods/gid-pod/log?pretty=false")
			  .andReturn(200, "root:x:0:\ndocker:x:42:\n")
			  .once();

		server.expect()
			  .delete()
			  .withPath("/api/v1/namespaces/jenkins/pods/gid-pod")
			  .andReturn(200, new StatusBuilder().build())
			  .once();

		var pod = new PodBuilder().withNewMetadata()
								  .withName("gid-pod")
								  .withNamespace("jenkins")
								  .endMetadata()
								  .withNewSpec()
								  .withNodeSelector(Map.of("node", "jenkins"))
								  .addNewContainer()
								  .withName("gid-container")
								  .withImage("bash:42")
								  .withArgs("cat", "/etc/group")
								  .addNewVolumeMount()
								  .withName("group")
								  .withMountPath("/etc/group")
								  .withReadOnly(true)
								  .endVolumeMount()
								  .endContainer()
								  .addNewVolume()
								  .withName("group")
								  .withNewHostPath()
								  .withPath("/etc/group")
								  .endHostPath()
								  .endVolume()
								  .endSpec()
								  .build();

		// When
		String result = k8sApiClient.runTemporaryPod(pod);

		// Then
		assertThat(result).isEqualTo("root:x:0:\ndocker:x:42:\n");

		Map<String, Object> createRequest = parseJson(server.takeRequest().getUtf8Body());
		assertThat(((Map<String, Object>) createRequest.get("metadata")).get("name")).isEqualTo("gid-pod");
		assertThat(((Map<String, Object>) createRequest.get("metadata")).get("namespace")).isEqualTo("jenkins");
		Map<String, Object> spec = (Map<String, Object>) createRequest.get("spec");
		assertThat(spec.get("restartPolicy")).isEqualTo("Never");
		assertThat(((Map<String, Object>) spec.get("nodeSelector")).get("node")).isEqualTo("jenkins");

		List<Map<String, Object>> containers = (List<Map<String, Object>>) spec.get("containers");
		assertThat(containers).hasSize(1);
		Map<String, Object> container = containers.get(0);
		assertThat(container.get("name")).isEqualTo("gid-container");
		assertThat(container.get("image")).isEqualTo("bash:42");
		assertThat((List<String>) container.get("args")).containsExactly("cat", "/etc/group");

		List<Map<String, Object>> volumeMounts = (List<Map<String, Object>>) container.get("volumeMounts");
		assertThat(volumeMounts.get(0)).containsEntry("mountPath", "/etc/group").containsEntry("readOnly", true);

		List<Map<String, Object>> volumes = (List<Map<String, Object>>) spec.get("volumes");
		assertThat(((Map<String, Object>) volumes.get(0).get("hostPath")).get("path")).isEqualTo("/etc/group");
	}

	// ========================================
	// Query Operations Tests
	// ========================================

	@Test
	void getCustomResourceReturnsListOfCustomResources() {
		// Given
		server.expect()
			  .get()
			  .withPath("/apis")
			  .andReturn(
				  200, Map.of(
					  "groups", List.of(Map.of(
						  "name", "example.io",
						  "preferredVersion", Map.of("version", "v1"),
						  "versions", List.of(Map.of("version", "v1"))
					  ))
				  )
			  )
			  .once();
		server.expect()
			  .get()
			  .withPath("/apis/example.io/v1")
			  .andReturn(
				  200, Map.of(
					  "resources", List.of(Map.of(
						  "name", "widgets",
						  "singularName", "widget",
						  "namespaced", true,
						  "kind", "Widget",
						  "shortNames", List.of()
					  ))
				  )
			  )
			  .once();
		server.expect()
			  .get()
			  .withPath("/apis/example.io/v1/widgets")
			  .andReturn(
				  200, Map.of(
					  "apiVersion", "example.io/v1",
					  "kind", "WidgetList",
					  "items", List.of(
						  Map.of(
							  "apiVersion",
							  "example.io/v1",
							  "kind",
							  "Widget",
							  "metadata",
							  Map.of("namespace", "ns-a", "name", "widget-a")
						  ),
						  Map.of(
							  "apiVersion",
							  "example.io/v1",
							  "kind",
							  "Widget",
							  "metadata",
							  Map.of("namespace", "ns-b", "name", "widget-b")
						  )
					  )
				  )
			  )
			  .once();

		// When
		List<K8sClient.CustomResource> result = k8sApiClient.getCustomResource("widget");

		// Then
		assertThat(result).containsExactly(
			new K8sClient.CustomResource("ns-a", "widget-a"),
			new K8sClient.CustomResource("ns-b", "widget-b")
		);
	}

	@Test
	void getAnnotationRetrievesAnnotationValue() {
		// Given
		var pod = new PodBuilder()
			.withNewMetadata()
			.withName("test-pod")
			.withNamespace("default")
			.withAnnotations(Map.of("key1", "value1", "key2", "value2"))
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/default/pods/test-pod")
			  .andReturn(200, pod)
			  .once();

		// When
		String value = k8sApiClient.getAnnotation("pod", "test-pod", "key1", "default");

		// Then
		assertThat(value).isEqualTo("value1");
	}

	@Test
	void getAnnotationReturnsNullForNonExistingAnnotation() {
		// Given
		var pod = new PodBuilder()
			.withNewMetadata()
			.withName("test-pod")
			.withNamespace("default")
			.withAnnotations(Map.of("key1", "value1"))
			.endMetadata()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/default/pods/test-pod")
			  .andReturn(200, pod)
			  .once();

		// When
		String value = k8sApiClient.getAnnotation("pod", "test-pod", "non-existing", "default");

		// Then
		assertThat(value).isNull();
	}

	@Test
	void getCurrentContextReturnsContextName() {
		// When
		String context = k8sApiClient.getCurrentContext();

		// Then
		assertThat(context).isNotNull();
		// Note: Actual value depends on mock client configuration
	}

	// ========================================
	// Wait Operations Tests
	// ========================================

	@Test
	void waitForResourcePhaseWaitsForPodToReachRunningPhase() {
		// Given
		var podRunning = new PodBuilder()
			.withNewMetadata()
			.withName("test-pod")
			.withNamespace("test-ns")
			.endMetadata()
			.withNewStatus()
			.withPhase("Running")
			.endStatus()
			.build();
		server.expect().get().withPath("/api/v1/namespaces/test-ns/pods/test-pod").andReturn(200, podRunning).once();

		// When
		k8sApiClient.waitForResourcePhase("pod", "test-pod", "test-ns", "Running", 5, 1);

		// Then
		assertThat(server.getRequestCount()).isEqualTo(1);
	}

	@Test
	void waitForResourcePhaseRetriesUntilPhaseIsReached() {
		// Given
		var podPending = new PodBuilder()
			.withNewMetadata().withName("test-pod").withNamespace("test-ns").endMetadata()
			.withNewStatus().withPhase("Pending").endStatus()
			.build();
		var podRunning = new PodBuilder()
			.withNewMetadata().withName("test-pod").withNamespace("test-ns").endMetadata()
			.withNewStatus().withPhase("Running").endStatus()
			.build();
		server.expect().get().withPath("/api/v1/namespaces/test-ns/pods/test-pod").andReturn(200, podPending).once();
		server.expect().get().withPath("/api/v1/namespaces/test-ns/pods/test-pod").andReturn(200, podPending).once();
		server.expect().get().withPath("/api/v1/namespaces/test-ns/pods/test-pod").andReturn(200, podRunning).once();

		// When
		k8sApiClient.waitForResourcePhase("pod", "test-pod", "test-ns", "Running", 10, 1);

		// Then
		assertThat(server.getRequestCount()).isEqualTo(3);
	}

	@Test
	void waitForResourcePhaseThrowsExceptionOnTimeout() {
		// Given
		var podPending = new PodBuilder()
			.withNewMetadata()
			.withName("test-pod")
			.withNamespace("test-ns")
			.endMetadata()
			.withNewStatus()
			.withPhase("Pending")
			.endStatus()
			.build();

		server.expect()
			  .get()
			  .withPath("/api/v1/namespaces/test-ns/pods/test-pod")
			  .andReturn(200, podPending)
			  .always();

		// When/Then
		var exception = assertThrows(
			RuntimeException.class,
			() -> k8sApiClient.waitForResourcePhase("pod", "test-pod", "test-ns", "Running", 2, 1)
		);
		assertThat(exception.getMessage()).contains("Timeout reached");
	}

	@Test
	void waitForResourcePhaseWithDefaultTimeout() {
		// Given
		var podRunning = new PodBuilder()
			.withNewMetadata().withName("test-pod").withNamespace("test-ns").endMetadata()
			.withNewStatus().withPhase("Running").endStatus()
			.build();
		server.expect().get().withPath("/api/v1/namespaces/test-ns/pods/test-pod").andReturn(200, podRunning).always();

		// When
		k8sApiClient.waitForResourcePhase("pod", "test-pod", "test-ns", "Running");

		// Then
		assertThat(server.getRequestCount()).isEqualTo(1);
	}

	@Test
	void waitForResourcePhaseValidatesParameters() {
		// When/Then
		var exception = assertThrows(
			IllegalArgumentException.class,
			() -> k8sApiClient.waitForResourcePhase("", "test-pod", "test-ns", "Running", 60, 1)
		);
		assertThat(exception.getMessage()).contains("Resource type");

		exception = assertThrows(
			IllegalArgumentException.class,
			() -> k8sApiClient.waitForResourcePhase("pod", "test-pod", "test-ns", "Running", 0, 1)
		);
		assertThat(exception.getMessage()).contains("Timeout");

		exception = assertThrows(
			IllegalArgumentException.class,
			() -> k8sApiClient.waitForResourcePhase("pod", "test-pod", "test-ns", "Running", 60, 0)
		);
		assertThat(exception.getMessage()).contains("check interval");
	}

	// ========================================
	// Edge Cases and Error Handling Tests
	// ========================================

	@Test
	void resolvesDefaultNamespaceForEmptyString() throws InterruptedException {
		// Given
		server.expect()
			  .post()
			  .withPath("/api/v1/namespaces/default/secrets")
			  .andReturn(
				  201, new SecretBuilder()
					  .withNewMetadata().withName("test-secret").withNamespace("default").endMetadata()
					  .withType("Opaque")
					  .build()
			  )
			  .once();

		// When
		k8sApiClient.createSecret("Opaque", "test-secret", "", new Tuple("key", "value"));

		// Then
		var request = server.getLastRequest();
		assertThat(request.getMethod()).isEqualTo("POST");
		assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/default/secrets");
		Map<String, Object> body = parseJson(request.getUtf8Body());
		assertThat(((Map<String, Object>) body.get("metadata")).get("namespace")).isEqualTo("default");
	}

	@Test
	void handlesMultipleResourceTypesInGetResourceClient() throws InterruptedException {
		// Given
		var deployment = new io.fabric8.kubernetes.api.model.apps.DeploymentBuilder()
			.withNewMetadata().withName("test-deploy").withNamespace("default").endMetadata()
			.build();
		server.expect()
			  .get()
			  .withPath("/apis/apps/v1/namespaces/default/deployments/test-deploy")
			  .andReturn(200, deployment)
			  .once();
		server.expect()
			  .delete()
			  .withPath("/apis/apps/v1/namespaces/default/deployments/test-deploy")
			  .andReturn(200, new StatusBuilder().build())
			  .once();

		// When
		k8sApiClient.delete("deployment", "default", "test-deploy");

		// Then
		var request = server.getLastRequest();
		assertThat(request.getMethod()).isEqualTo("DELETE");
		assertThat(request.getPath()).isEqualTo("/apis/apps/v1/namespaces/default/deployments/test-deploy");
	}

	@Test
	void customResourceClassIsImmutable() {
		// When
		var cr = new K8sClient.CustomResource("test-ns", "test-name");

		// Then
		assertThat(cr.namespace()).isEqualTo("test-ns");
		assertThat(cr.name()).isEqualTo("test-name");
	}

	@Test
	void waitForResourcePhaseResolvesArgoCDCustomResourceViaDiscovery() {
		// Given
		server.expect()
			  .get()
			  .withPath("/apis")
			  .andReturn(
				  200, Map.of(
					  "groups", List.of(Map.of(
						  "name", "argoproj.io",
						  "preferredVersion", Map.of("version", "v1beta1"),
						  "versions", List.of(Map.of("version", "v1beta1"))
					  ))
				  )
			  )
			  .once();

		server.expect()
			  .get()
			  .withPath("/apis/argoproj.io/v1beta1")
			  .andReturn(
				  200, Map.of(
					  "resources", List.of(Map.of(
						  "name", "argocds",
						  "singularName", "argocd",
						  "namespaced", true,
						  "kind", "ArgoCD",
						  "shortNames", List.of()
					  ))
				  )
			  )
			  .once();

		GenericKubernetesResource argocdResource = new GenericKubernetesResourceBuilder()
			.withApiVersion("argoproj.io/v1beta1")
			.withKind("ArgoCD")
			.withNewMetadata()
			.withName("argocd")
			.withNamespace("argocd")
			.endMetadata()
			.addToAdditionalProperties("status", Map.of("phase", "Available"))
			.build();

		AtomicBoolean argocdResourceWasRequested = new AtomicBoolean(false);

		server.expect()
			  .get()
			  .withPath("/apis/argoproj.io/v1beta1/namespaces/argocd/argocds/argocd")
			  .andReply(
				  200, request -> {
					  argocdResourceWasRequested.set(true);
					  return argocdResource;
				  }
			  )
			  .once();

		// When
		k8sApiClient.waitForResourcePhase("argocd", "argocd", "argocd", "Available", 5, 1);

		// Then
		assertThat(argocdResourceWasRequested.get()).isTrue();
		assertThat(argocdResource.getApiVersion()).isEqualTo("argoproj.io/v1beta1");
		assertThat(argocdResource.getKind()).isEqualTo("ArgoCD");
		assertThat(argocdResource.getMetadata().getName()).isEqualTo("argocd");
		assertThat(argocdResource.getMetadata().getNamespace()).isEqualTo("argocd");
	}

	@Test
	void throwsKubernetesApiResourceNotFoundExceptionWhenCustomResourceCannotBeResolved() {
		// Given
		server.expect()
			  .get()
			  .withPath("/apis")
			  .andReturn(
				  200, Map.of(
					  "groups", List.of(Map.of(
						  "name", "argoproj.io",
						  "preferredVersion", Map.of("version", "v1beta1"),
						  "versions", List.of(Map.of("version", "v1beta1"))
					  ))
				  )
			  )
			  .once();

		server.expect()
			  .get()
			  .withPath("/apis/argoproj.io/v1beta1")
			  .andReturn(
				  200, Map.of(
					  "resources", List.of(Map.of(
						  "name", "argocds",
						  "singularName", "argocd",
						  "namespaced", true,
						  "kind", "ArgoCD",
						  "shortNames", List.of()
					  ))
				  )
			  )
			  .once();

		// When/Then
		var exception = assertThrows(
			K8sClient.KubernetesApiResourceNotFoundException.class,
			() -> k8sApiClient.getAnnotation("does-not-exist", "some-resource", "some-annotation", "argocd")
		);

		assertThat(exception.getMessage())
			.isEqualTo("No API resource found for custom resource type 'does-not-exist'");
	}

	private static Map<String, Object> parseJson(String json) {
		return OBJECT_MAPPER.readValue(json, JSON_MAP_TYPE);
	}

	private static List<Map<String, Object>> parseJsonList(String json) {
		return OBJECT_MAPPER.readValue(json, JSON_LIST_TYPE);
	}

}
