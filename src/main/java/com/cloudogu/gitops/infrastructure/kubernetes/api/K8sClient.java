package com.cloudogu.gitops.infrastructure.kubernetes.api;

import com.cloudogu.gitops.config.Credentials;
import com.cloudogu.gitops.utils.MapUtils;
import com.cloudogu.gitops.utils.Tuple;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.NamedContext;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeAddress;
import io.fabric8.kubernetes.api.model.NodeList;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.ServicePortBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionSpec;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.ResourceNotFoundException;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.micronaut.core.util.StringUtils;
import jakarta.inject.Singleton;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.type.TypeReference;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Kubernetes client using Fabric8 Kubernetes Client.
 */
@Singleton
@SuppressWarnings("java:S3776")
@Slf4j
public class K8sClient {

	private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
	};

	private static final String DEFAULT_NAMESPACE = "default";
	private static final String INTERNAL_IP_TYPE = "InternalIP";
	private static final String DOCKER_CONFIG_JSON_TYPE = "kubernetes.io/dockerconfigjson";
	private static final String DOCKER_CONFIG_JSON_KEY = ".dockerconfigjson";
	private static final String NOT_FOUND_IN_NAMESPACE = " not found in namespace ";
	private static final String APPLIED_PREFIX = "Applied ";
	private static final int MAX_CRD_NAME_LENGTH = 253;
	private static final Pattern CRD_NAME_LABEL = Pattern.compile(
		"[a-z0-9](?:[-a-z0-9]*[a-z0-9])?"
	);
	private static final ResourceDefinitionContext OPENSHIFT_PROJECT_CONTEXT = new ResourceDefinitionContext.Builder()
		.withGroup("project.openshift.io")
		.withVersion("v1")
		.withKind("Project")
		.withPlural("projects")
		.withNamespaced(false)
		.build();

	private static final int DEFAULT_TIMEOUT_SECONDS = 60;
	private static final int DEFAULT_CHECK_INTERVAL_SECONDS = 1;
	private static final int FABRIC8_REQUEST_TIMEOUT_MILLIS = 60_000;
	private static final int FABRIC8_CONNECTION_TIMEOUT_MILLIS = 10_000;
	private static final int MILLIS_PER_SECOND = 1000;
	private static final int DEFAULT_SLEEP_TIME_MILLIS = MILLIS_PER_SECOND;
	private static final int DEFAULT_RETRIES = 120;

	protected int sleepTimeMillis = DEFAULT_SLEEP_TIME_MILLIS;
	protected int defaultRetries = DEFAULT_RETRIES;

	/**
	 * -- GETTER --
	 * Returns the underlying fabric8 client.
	 * <p>
	 * <p>
	 * -- SETTER --
	 * Replaces the underlying fabric8 client, mainly for tests.
	 *
	 * @return the fabric8 client
	 * @param client the fabric8 client to use
	 */
	@Setter
	@Getter
	private KubernetesClient client;
	/**
	 * -- SETTER --
	 * Sets the GitOps Playground config after construction.
	 *
	 * @param gopConfig the GitOps Playground config; may be null
	 */
	@Setter
	private com.cloudogu.gitops.config.Config gopConfig;

	/**
	 * Creates a client with default fabric8 configuration and no playground config.
	 */
	public K8sClient() {
		this(null);
	}

	/**
	 * Creates a client with default fabric8 configuration.
	 *
	 * @param gopConfig the GitOps Playground config, used e.g. to detect OpenShift mode; may be null
	 */
	public K8sClient(com.cloudogu.gitops.config.Config gopConfig) {
		io.fabric8.kubernetes.client.Config config = new ConfigBuilder().withRequestTimeout(
																			FABRIC8_REQUEST_TIMEOUT_MILLIS)
																		.withConnectionTimeout(
																			FABRIC8_CONNECTION_TIMEOUT_MILLIS)
																		.build();

		this.client = new KubernetesClientBuilder().withConfig(config).build();
		this.gopConfig = gopConfig;
	}

	/**
	 * Waits for the first node in the cluster to become available.
	 *
	 * @return The name of the first available node
	 */
	public String waitForNode() {
		log.debug("Waiting for first node of the cluster to become ready");

		String nodeName = waitForResourceWithRetry(
			"node", () -> {
				NodeList nodes = client.nodes().list();
				if (nodes != null && nodes.getItems() != null && !nodes.getItems().isEmpty()) {
					return nodes.getItems().get(0).getMetadata().getName();
				}
				return null;
			}
		);

		log.debug("First node of the cluster is ready: {}", nodeName);
		return nodeName;
	}

	/**
	 * Waits for and retrieves the internal IP address of the first node.
	 *
	 * @return the internal IP address of the first node
	 */
	public String waitForInternalNodeIp() {
		String nodeName = waitForNode();
		log.debug("Waiting for internal IP of node {}", nodeName);

		String internalIp = waitForResourceWithRetry(
			"internal IP of node " + nodeName,
			() -> findInternalNodeIp(nodeName)
		);

		log.debug("Internal IP of node {}: {}", nodeName, internalIp);
		return internalIp;
	}

	private String findInternalNodeIp(String nodeName) {
		Node node = client.nodes().withName(nodeName).get();
		if (node != null && node.getStatus() != null && node.getStatus().getAddresses() != null) {
			for (NodeAddress address : node.getStatus().getAddresses()) {
				if (INTERNAL_IP_TYPE.equals(address.getType())) {
					return address.getAddress();
				}
			}
		}
		return null;
	}

	/**
	 * Waits for a service's NodePort to become available.
	 *
	 * @param serviceName name of the service to inspect
	 * @param namespace   namespace of the service; empty means the default namespace
	 * @return the NodePort of the service's first port
	 */
	public String waitForNodePort(String serviceName, String namespace) {
		log.debug("Getting node port for service {}, ns={}", serviceName, namespace);

		String nodePort = waitForResourceWithRetry(
			"node port for service " + serviceName,
			() -> findServiceNodePort(serviceName, namespace)
		);

		log.debug("Node port for service {}, ns={}: {}", serviceName, namespace, nodePort);
		return nodePort;
	}

	private String findServiceNodePort(String serviceName, String namespace) {
		Service service = client.services().inNamespace(namespace).withName(serviceName).get();
		if (service != null && service.getSpec() != null && service.getSpec().getPorts() != null && !service.getSpec()
																											.getPorts()
																											.isEmpty()) {
			Integer port = service.getSpec().getPorts().get(0).getNodePort();
			return port != null ? port.toString() : null;
		}
		return null;
	}

	/**
	 * Creates a NodePort service (idempotent).
	 *
	 * @param name      name of the service to create
	 * @param tcp       port mapping in the form {@code port[:targetPort]}
	 * @param nodePort  fixed node port to expose; empty for auto-assignment
	 * @param namespace target namespace; empty means the default namespace
	 */
	public void createServiceNodePort(String name, String tcp, String nodePort, String namespace) {
		log.debug("Creating NodePort service {} in namespace {}", name, namespace);

		String[] ports = tcp.split(":");
		int port = Integer.parseInt(ports[0]);
		int targetPort = ports.length > 1 ? Integer.parseInt(ports[1]) : port;

		ServicePort servicePort = new ServicePortBuilder().withPort(port)
														  .withTargetPort(new IntOrString(targetPort))
														  .build();
		if (nodePort != null && !nodePort.isEmpty()) {
			servicePort.setNodePort(Integer.parseInt(nodePort));
		}

		Service service = new ServiceBuilder().withNewMetadata()
											  .withName(name)
											  .withNamespace(resolveNamespace(namespace))
											  .endMetadata()
											  .withNewSpec()
											  .withType("NodePort")
											  .withPorts(servicePort)
											  .endSpec()
											  .build();

		executeWithErrorHandling(
			"create NodePort service " + name, () -> {
				client.services()
					  .inNamespace(resolveNamespace(namespace))
					  .resource(service)
					  .createOr(NonDeletingOperation::update);
				return null;
			}
		);

		log.debug("NodePort service {} created/updated successfully", name);
	}

	/**
	 * Creates a namespace (or an OpenShift project) if it does not already exist (idempotent).
	 *
	 * @param name name of the namespace to create
	 */
	public void createNamespace(String name) {
		K8sClientHelper.validateNamespaceName(name);

		if (!namespaceExists(name)) {
			log.debug("Namespace {} does not exist, proceeding to create.", name);

			if (runInOpenshift()) {
				GenericKubernetesResource project = new GenericKubernetesResourceBuilder()
					.withApiVersion("project.openshift.io/v1")
					.withKind("Project")
					.withNewMetadata()
					.withName(name)
					.endMetadata()
					.build();
				executeWithErrorHandling(
					"create project " + name, () -> {
						client.genericKubernetesResources(OPENSHIFT_PROJECT_CONTEXT).resource(project).create();
						return null;
					}
				);
				log.debug("Project {} created successfully.", name);
			} else {
				Namespace namespace = new NamespaceBuilder().withNewMetadata().withName(name).endMetadata().build();

				executeWithErrorHandling(
					"create namespace " + name, () -> {
						client.namespaces().resource(namespace).create();
						return null;
					}
				);

				log.debug("Namespace {} created successfully.", name);
			}
		}
	}

	/**
	 * Creates multiple namespaces.
	 *
	 * @param names names of the namespaces to create
	 */
	public void createNamespaces(List<String> names) {
		if (names == null) {
			throw new IllegalArgumentException("Namespaces must be provided and cannot be null.");
		}
		for (String name : names) {
			createNamespace(name);
		}
	}

	/**
	 * Checks if a namespace exists.
	 *
	 * @param namespace name of the namespace to check
	 * @return true if the namespace exists
	 */
	public boolean namespaceExists(String namespace) {
		try {
			Namespace ns = client.namespaces().withName(namespace).get();
			if (ns != null) {
				log.debug("Namespace {} already exists.", namespace);
				return true;
			}
		} catch (Exception e) {
			log.trace("Namespace {} does not exist: {}", namespace, e.getMessage());
		}
		return false;
	}

	/**
	 * Checks if a resource exists. Custom resources are resolved via Kubernetes API discovery.
	 *
	 * @param resource  resource type, e.g. {@code application} or {@code secret}
	 * @param name      resource name
	 * @param namespace namespace of the resource; empty means the default namespace
	 * @return true if the resource exists
	 */
	public boolean resourceExists(String resource, String name, String namespace) {
		try {
			Resource<? extends HasMetadata> resourceClient = K8sClientHelper.getResourceClient(
				client,
				resource,
				name,
				resolveNamespace(namespace)
			);
			return resourceClient.get() != null;
		} catch (KubernetesApiResourceNotFoundException e) {
			log.trace("Resource type {} is not available: {}", resource, e.getMessage());
			return false;
		}
	}

	/**
	 * Creates or updates a generic secret (idempotent).
	 *
	 * @param type      secret type; {@code generic} is mapped to {@code Opaque}
	 * @param name      name of the secret
	 * @param namespace target namespace; empty means the default namespace
	 * @param literals  key-value pairs stored as string data
	 */
	public void createSecret(String type, String name, String namespace, Tuple<?, ?>... literals) {
		log.debug("Creating secret {} of type {} in namespace {}", name, type, namespace);

		Map<String, String> data = new HashMap<>();
		if (literals != null) {
			for (Tuple<?, ?> tuple : literals) {
				data.put(String.valueOf(tuple.getFirst()), String.valueOf(tuple.getSecond()));
			}
		}

		String resolvedType = "generic".equals(type) ? "Opaque" : type;
		Secret secret = new SecretBuilder().withNewMetadata()
										   .withName(name)
										   .withNamespace(resolveNamespace(namespace))
										   .endMetadata()
										   .withType(resolvedType)
										   .withStringData(data)
										   .build();

		executeWithErrorHandling(
			"create secret " + name, () -> {
				client.secrets()
					  .inNamespace(resolveNamespace(namespace))
					  .resource(secret)
					  .createOr(NonDeletingOperation::update);
				return null;
			}
		);

		log.debug("Secret {} created/updated successfully", name);
	}

	/**
	 * Creates or updates an image pull secret (idempotent).
	 *
	 * @param name      name of the secret
	 * @param namespace target namespace; empty means the default namespace
	 * @param host      registry host the credentials belong to
	 * @param user      registry username
	 * @param password  registry password
	 */
	public void createImagePullSecret(String name, String namespace, String host, String user, String password) {
		log.debug("Creating image pull secret {} in namespace {}", name, namespace);

		String auth = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
		String dockerConfig = Serialization.asJson(
			Map.of("auths", Map.of(host, Map.of("username", user, "password", password, "auth", auth)))
		);

		Secret secret = new SecretBuilder().withNewMetadata()
										   .withName(name)
										   .withNamespace(resolveNamespace(namespace))
										   .endMetadata()
										   .withType(DOCKER_CONFIG_JSON_TYPE)
										   .addToStringData(DOCKER_CONFIG_JSON_KEY, dockerConfig)
										   .build();

		executeWithErrorHandling(
			"create image pull secret " + name, () -> {
				client.secrets()
					  .inNamespace(resolveNamespace(namespace))
					  .resource(secret)
					  .createOr(NonDeletingOperation::update);
				return null;
			}
		);

		log.debug("Image pull secret {} created/updated successfully", name);
	}

	/**
	 * Retrieves the {@code namespaces} data from an ArgoCD secret, waiting for the secret to appear.
	 *
	 * @param name      name of the secret
	 * @param namespace namespace of the secret; empty means the default namespace
	 * @return the base64-encoded {@code namespaces} value of the secret
	 */
	public String getArgoCDNamespacesSecret(String name, String namespace) {
		log.debug("Getting Secret {} from namespace {}", name, namespace);

		return waitForResourceWithRetry(
			"secret " + name, () -> {
				Secret secret = client.secrets().inNamespace(resolveNamespace(namespace)).withName(name).get();

				return (secret != null && secret.getData() != null && secret.getData()
																			.containsKey("namespaces")) ? secret.getData()
																												.get(
																													"namespaces") : null;
			}
		);
	}

	/**
	 * Extracts credentials from a secret using the default keys {@code username} and {@code
	 * password}.
	 *
	 * @param secretname name of the secret
	 * @param namespace  namespace of the secret
	 * @return the decoded credentials
	 */
	public Credentials getCredentialsFromSecret(String secretname, String namespace) {
		return getCredentialsFromSecret(secretname, namespace, "username", "password");
	}

	/**
	 * Extracts credentials from a Kubernetes secret.
	 *
	 * @param secretname  name of the secret
	 * @param namespace   namespace of the secret
	 * @param usernameKey data key holding the username
	 * @param passwordKey data key holding the password
	 * @return the decoded credentials
	 */
	public Credentials getCredentialsFromSecret(
		String secretname,
		String namespace,
		String usernameKey,
		String passwordKey) {
		return executeWithErrorHandling(
			"get credentials from secret " + secretname,
			() -> resolveCredentialsFromSecret(secretname, namespace, usernameKey, passwordKey)
		);
	}

	private Credentials resolveCredentialsFromSecret(
		String secretname,
		String namespace,
		String usernameKey,
		String passwordKey) {
		Secret secret = client.secrets().inNamespace(namespace).withName(secretname).get();
		if (secret == null || secret.getData() == null) {
			throw new IllegalStateException("Secret " + secretname + NOT_FOUND_IN_NAMESPACE + namespace);
		}

		Map<String, String> secretData = secret.getData();
		String username = new String(Base64.getDecoder().decode(secretData.get(usernameKey)), StandardCharsets.UTF_8);
		String password = new String(Base64.getDecoder().decode(secretData.get(passwordKey)), StandardCharsets.UTF_8);
		return new Credentials(username, password);
	}

	/**
	 * Extracts credentials from a Kubernetes secret using a Credentials object as input.
	 *
	 * @param credentials reference describing secret name, namespace and data keys
	 * @return a copy of the input with username and password resolved from the secret
	 */
	public Credentials getCredentialsFromSecret(Credentials credentials) {
		return executeWithErrorHandling(
			"get credentials from secret " + credentials.getSecretName(),
			() -> resolveCredentialsFromSecret(credentials)
		);
	}

	private Credentials resolveCredentialsFromSecret(Credentials credentials) {
		Secret secret = client.secrets()
							  .inNamespace(credentials.getSecretNamespace())
							  .withName(credentials.getSecretName())
							  .get();
		if (secret == null || secret.getData() == null) {
			throw new IllegalStateException("Secret " + credentials.getSecretName() + NOT_FOUND_IN_NAMESPACE + credentials.getSecretNamespace());
		}

		Map<String, String> secretData = secret.getData();
		String usernameEncoded = secretData.get(credentials.getUsernameKey());
		String username = usernameEncoded != null ? new String(
			Base64.getDecoder()
				  .decode(usernameEncoded), StandardCharsets.UTF_8
		) : credentials.getUsername();
		String password = new String(
			Base64.getDecoder()
				  .decode(secretData.get(credentials.getPasswordKey())), StandardCharsets.UTF_8
		);

		Credentials credentialsNew = new Credentials(credentials);
		credentialsNew.setUsername(username);
		credentialsNew.setPassword(password);

		return credentialsNew;
	}

	/**
	 * Creates or updates a ConfigMap from a file (idempotent).
	 *
	 * @param name      name of the ConfigMap
	 * @param namespace target namespace; empty means the default namespace
	 * @param filePath  path of the file whose content becomes the ConfigMap data
	 */
	public void createConfigMapFromFile(String name, String namespace, String filePath) {
		log.debug("Creating ConfigMap {} from file {} in namespace {}", name, filePath, namespace);

		File file = new File(filePath);
		if (!file.exists()) {
			throw new IllegalStateException("File not found: " + filePath);
		}

		String fileContent;
		try {
			fileContent = Files.readString(file.toPath());
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read file: " + filePath, e);
		}

		Map<String, String> data = Map.of(file.getName(), fileContent);

		ConfigMap configMap = new ConfigMapBuilder().withNewMetadata()
													.withName(name)
													.withNamespace(resolveNamespace(namespace))
													.endMetadata()
													.withData(data)
													.build();

		executeWithErrorHandling(
			"create ConfigMap " + name + " from file", () -> {
				client.configMaps()
					  .inNamespace(resolveNamespace(namespace))
					  .resource(configMap)
					  .createOr(NonDeletingOperation::update);
				return null;
			}
		);

		log.debug("ConfigMap {} created/updated successfully", name);
	}

	/**
	 * Retrieves a value from a ConfigMap in the current namespace.
	 *
	 * @param mapName name of the ConfigMap
	 * @param key     data key to read
	 * @return the value stored under the given key
	 */
	public String getConfigMap(String mapName, String key) {
		String namespace = getCurrentNamespace();

		log.debug("Getting ConfigMap {}/{}, key: {}", namespace, mapName, key);

		ConfigMap configMap = client.configMaps().inNamespace(namespace).withName(mapName).get();

		if (configMap == null) {
			throw new IllegalStateException("Could not fetch configmap " + mapName + " from namespace " + namespace);
		}

		if (configMap.getData() == null || !configMap.getData().containsKey(key)) {
			throw new IllegalStateException("Could not fetch " + key + " within config-map " + mapName + " from namespace " + namespace);
		}

		return configMap.getData().get(key);
	}

	/**
	 * Lists CRDs in the requested API group after verifying that the entire cluster-wide response is complete.
	 *
	 * @param group API group to match against each CRD's {@code spec.group}
	 * @return all matching CRDs, or an empty list if the complete response contains no matches
	 */
	public List<CustomResourceDefinition> listCrdsByGroup(String group) {
		StrictCustomResourceDefinitionList definitions;
		try {
			definitions = client.resources(CustomResourceDefinition.class, StrictCustomResourceDefinitionList.class).list();
		} catch (KubernetesClientException exception) {
			throw new IllegalStateException(
				"Failed to list customresourcedefinitions.apiextensions.k8s.io for group %s: %s"
					.formatted(group, exception.getMessage()), exception);
		}
		if (definitions == null || !definitions.isComplete()) {
			throw new IllegalStateException("Incomplete CRD list for group " + group);
		}
		List<CustomResourceDefinition> matches = new ArrayList<>();
		for (CustomResourceDefinition definition : definitions.getItems()) {
			if (!isListableCrd(definition)) {
				throw new IllegalStateException("Incomplete CRD in list for group " + group);
			}
			if (group.equals(definition.getSpec().getGroup())) {
				matches.add(definition);
			}
		}
		return matches;
	}

	private static boolean isListableCrd(CustomResourceDefinition definition) {
		return definition != null && isV1Crd(definition) && hasCrdNameAndGroup(definition);
	}

	private static boolean isV1Crd(CustomResourceDefinition definition) {
		return "CustomResourceDefinition".equals(definition.getKind())
			&& "apiextensions.k8s.io/v1".equals(definition.getApiVersion());
	}

	private static boolean hasCrdNameAndGroup(CustomResourceDefinition definition) {
		return definition.getMetadata() != null && StringUtils.hasText(definition.getMetadata().getName())
			&& definition.getSpec() != null && StringUtils.hasText(definition.getSpec().getGroup());
	}

	/**
	 * Checks for a named cluster-scoped resource.
	 *
	 * @param <T> Fabric8 model type of the cluster-scoped resource
	 * @param type model class identifying the Kubernetes resource endpoint to query
	 * @param name value of {@code metadata.name} to look up
	 * @return true if the named resource exists, or false if Kubernetes responds with HTTP 404
	 */
	public <T extends HasMetadata> boolean clusterResourceExists(Class<T> type, String name) {
		try {
			return getClusterResource(type, name) != null;
		} catch (KubernetesClientException exception) {
			throw new IllegalStateException("Failed to get %s %s: %s"
				.formatted(type.getSimpleName(), name, exception.getMessage()), exception);
		}
	}

	private <T extends HasMetadata> T getClusterResource(Class<T> type, String name) {
		try {
			T existing = client.resources(type).withName(name).require();
			requireNamedResponse(existing, type.getSimpleName(), name, "GET");
			return existing;
		} catch (ResourceNotFoundException exception) {
			// Unlike get(), require() keeps a 404 distinguishable from a successful JSON null response.
			if (exception.getCause() instanceof KubernetesClientException cause) {
				if (cause.getCode() == HttpURLConnection.HTTP_NOT_FOUND) {
					return null;
				}
				throw cause;
			}
			throw exception;
		}
	}

	/**
	 * Creates a cluster-scoped resource.
	 *
	 * @param resource named resource definition to submit to Kubernetes
	 * @return true if creation succeeds, or false if Kubernetes reports {@code AlreadyExists}
	 */
	public boolean createClusterResource(HasMetadata resource) {
		String name = resource.getMetadata().getName();
		try {
			HasMetadata created = client.resource(resource).create();
			requireNamedResponse(created, resource.getKind(), name, "CREATE");
			return true;
		} catch (KubernetesClientException exception) {
			if (isAlreadyExists(exception)) {
				return false;
			}
			throw new IllegalStateException("Failed to create %s %s".formatted(resource.getKind(), name), exception);
		}
	}

	/**
	 * Creates missing CRDs and reuses existing definitions without modifying them. Waits for each CRD to report
	 * {@code Established=True}, including CRDs created concurrently by another client.
	 *
	 * @param yamlLocation HTTP(S) URL, file or directory containing at least one named {@code apiextensions.k8s.io/v1}
	 *                     CRD. Other resource kinds are ignored.
	 * @return true if this call created every CRD
	 */
	public boolean createMissingCrdsAndWait(String yamlLocation) {
		return bootstrapDefinitions(loadCrdManifests(yamlLocation), yamlLocation);
	}

	/**
	 * Creates missing CRDs from a parsed bundle and waits for every CRD to become established.
	 *
	 * @param bundle parsed Kubernetes resources containing the CRDs to bootstrap
	 * @param source bundle location used in validation errors
	 * @return true if this call created every CRD, or false if it reused any existing CRD
	 */
	public boolean createMissingCrdsAndWait(List<HasMetadata> bundle, String source) {
		return bootstrapDefinitions(crdDefinitions(bundle, source), source);
	}

	private boolean bootstrapDefinitions(List<CustomResourceDefinition> definitions, String yamlLocation) {
		if (definitions.isEmpty()) {
			throw new IllegalArgumentException("No CRDs found in " + yamlLocation);
		}
		boolean allCreated = true;
		for (CustomResourceDefinition definition : definitions) {
			String name = definition.getMetadata().getName();
			if (readCrd(name, "check whether it exists") != null || !createCrd(definition, name)) {
				allCreated = false;
			}
			waitForBootstrapCrd(name);
		}
		return allCreated;
	}

	private List<CustomResourceDefinition> loadCrdManifests(String yamlLocation) {
		File location = new File(yamlLocation);
		if (!location.isDirectory()) {
			return crdDefinitions(readYamlResources(yamlLocation), yamlLocation);
		}
		List<CustomResourceDefinition> definitions = new ArrayList<>();
		try {
			for (File file : listYamlFiles(location)) {
				String source = file.getAbsolutePath();
				definitions.addAll(crdDefinitions(readYamlResources(source), source));
			}
		} catch (IOException exception) {
			throw new UncheckedIOException("Failed to load CRD manifests from " + yamlLocation, exception);
		}
		return definitions;
	}

	/**
	 * Reads Kubernetes manifests from a single local file or HTTP(S) URL.
	 *
	 * @param source file path or URL of the YAML bundle
	 * @return the resources parsed from the bundle
	 */
	public List<HasMetadata> readYamlResources(String source) {
		try {
			if (source.startsWith("http://") || source.startsWith("https://")) {
				URLConnection connection = URI.create(source).toURL().openConnection();
				connection.setConnectTimeout(FABRIC8_CONNECTION_TIMEOUT_MILLIS);
				connection.setReadTimeout(FABRIC8_REQUEST_TIMEOUT_MILLIS);
				return readYamlResources(connection.getInputStream(), source);
			}
			return readYamlResources(Files.newInputStream(Path.of(source)), source);
		} catch (IOException exception) {
			throw new UncheckedIOException("Failed to load YAML from " + source, exception);
		}
	}

	/**
	 * Reads Kubernetes resources from a YAML stream and closes the stream.
	 *
	 * @param stream YAML input containing the Kubernetes manifests
	 * @param source location identifying the input in error messages
	 * @return the Kubernetes resources parsed from the stream
	 */
	public List<HasMetadata> readYamlResources(InputStream stream, String source) {
		return executeWithErrorHandling("load YAML from " + source, () -> loadYamlItems(stream, source));
	}

	private static List<CustomResourceDefinition> crdDefinitions(List<HasMetadata> resources, String source) {
		List<CustomResourceDefinition> definitions = new ArrayList<>();
		for (HasMetadata resource : resources) {
			if (!"CustomResourceDefinition".equals(resource.getKind())) {
				continue;
			}
			if (!(resource instanceof CustomResourceDefinition definition)
				|| !"apiextensions.k8s.io/v1".equals(resource.getApiVersion())) {
				throw new IllegalArgumentException(
					"Expected an apiextensions.k8s.io/v1 CRD in %s, found %s %s".formatted(
						source, resource.getApiVersion(), resource.getKind()
					)
				);
			}
			validateCrdName(definition, source);
			definitions.add(definition);
		}
		return definitions;
	}

	private static void validateCrdName(CustomResourceDefinition definition, String source) {
		String name = definition.getMetadata() == null ? null : definition.getMetadata().getName();
		if (name == null || name.length() > MAX_CRD_NAME_LENGTH || !isValidCrdName(name)) {
			throw new IllegalArgumentException("Invalid CRD name '%s' in %s".formatted(name, source));
		}

		String expectedName = getExpectedCrdName(definition.getSpec(), name, source);
		if (!name.equals(expectedName)) {
			throw new IllegalArgumentException(
				"Invalid CRD name '%s' in %s: expected '%s' from spec.names.plural and spec.group"
					.formatted(name, source, expectedName)
			);
		}
	}

	private static String getExpectedCrdName(CustomResourceDefinitionSpec spec, String name, String source) {
		String plural = spec == null || spec.getNames() == null ? null : spec.getNames().getPlural();
		String group = spec == null ? null : spec.getGroup();
		if (plural == null || plural.isBlank() || group == null || group.isBlank()) {
			throw new IllegalArgumentException(
				"Cannot validate CRD name '%s' in %s: spec.names.plural and spec.group are required".formatted(name, source)
			);
		}

		return "%s.%s".formatted(plural, group);
	}

	private static boolean isValidCrdName(String name) {
		for (String label : name.split("\\.", -1)) {
			if (!CRD_NAME_LABEL.matcher(label).matches()) {
				return false;
			}
		}
		return true;
	}

	private CustomResourceDefinition readCrd(String name, String purpose) {
		try {
			return getClusterResource(CustomResourceDefinition.class, name);
		} catch (KubernetesClientException exception) {
			throw new IllegalStateException(
				"Failed to read CRD %s to %s: %s".formatted(name, purpose, exception.getMessage()),
				exception
			);
		}
	}

	private boolean createCrd(CustomResourceDefinition definition, String name) {
		try {
			CustomResourceDefinition created = client.apiextensions()
				.v1()
				.customResourceDefinitions()
				.resource(definition)
				.create();
			requireNamedResponse(created, definition.getKind(), name, "CREATE");
			return true;
		} catch (KubernetesClientException exception) {
			if (!isAlreadyExists(exception)) {
				throw new IllegalStateException(
					"Failed to create CRD %s: %s".formatted(name, exception.getMessage()),
					exception
				);
			}
			if (readCrd(name, "resolve AlreadyExists after CREATE") == null) {
				throw new IllegalStateException(
					"CRD %s was not found after CREATE returned AlreadyExists".formatted(name),
					exception
				);
			}
			return false;
		}
	}

	private static void requireNamedResponse(HasMetadata response, String kind, String name, String operation) {
		if (response == null || !kind.equals(response.getKind()) || response.getMetadata() == null
			|| !name.equals(response.getMetadata().getName())) {
			throw new IllegalStateException("Incomplete %s response for %s %s".formatted(operation, kind, name));
		}
	}

	private static boolean isAlreadyExists(KubernetesClientException exception) {
		return exception.getCode() == HttpURLConnection.HTTP_CONFLICT && exception.getStatus() != null
			&& "AlreadyExists".equals(exception.getStatus().getReason());
	}

	private void waitForBootstrapCrd(String name) {
		log.debug("Waiting for CRD {} to become Established", name);
		try {
			for (int attempt = 1; attempt <= defaultRetries; attempt++) {
				if (isCrdEstablished(readCrd(name, "check Established=True"))) {
					return;
				}
				if (attempt < defaultRetries) {
					Thread.sleep(sleepTimeMillis);
				}
			}
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(
				"Interrupted while waiting for CRD %s to become Established".formatted(name),
				exception
			);
		}
		throw new IllegalStateException(
			"CRD %s did not become Established after %d checks".formatted(name, defaultRetries)
		);
	}

	/**
	 * Applies YAML resources from a URL, file or directory (recursively).
	 *
	 * @param yamlLocation http(s) URL, file path or directory path containing YAML resources
	 * @return a summary of how many resources were applied
	 */
	public String applyYaml(String yamlLocation) {
		log.debug("Applying YAML from {}", yamlLocation);

		if (yamlLocation.startsWith("http://") || yamlLocation.startsWith("https://")) {
			try {
				int appliedResources = applyYamlStream(
					URI.create(yamlLocation).toURL().openStream(),
					yamlLocation
				);
				return APPLIED_PREFIX + appliedResources + " resource(s) from " + yamlLocation;
			} catch (IOException | IllegalArgumentException e) {
				throw new UncheckedIOException("Failed to apply YAML from URL: " + yamlLocation, new IOException(e));
			}
		}

		File location = new File(yamlLocation);

		if (!location.exists()) {
			throw new IllegalStateException("File or directory not found: " + yamlLocation);
		}

		if (location.isDirectory()) {
			List<File> yamlFiles;
			try {
				yamlFiles = listYamlFiles(location);
			} catch (IOException e) {
				throw new UncheckedIOException("Failed to list YAML files in directory: " + yamlLocation, e);
			}

			int appliedResources = 0;
			for (File file : yamlFiles) {
				try {
					appliedResources += applyYamlStream(
						Files.newInputStream(file.toPath()),
						file.getAbsolutePath()
					);
				} catch (IOException e) {
					throw new UncheckedIOException("Failed to apply YAML file: " + file.getAbsolutePath(), e);
				}
			}

			return APPLIED_PREFIX + appliedResources + " resource(s) from directory " + yamlLocation;
		}

		try {
			int appliedResources = applyYamlStream(
				Files.newInputStream(location.toPath()),
				yamlLocation
			);
			return APPLIED_PREFIX + appliedResources + " resource(s) from " + yamlLocation;
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to apply YAML file: " + yamlLocation, e);
		}
	}

	private int applyYamlStream(InputStream stream, String sourceDescription) {
		List<HasMetadata> resources = executeWithErrorHandling(
			"load YAML from " + sourceDescription,
			() -> loadYamlItems(stream, sourceDescription)
		);

		for (HasMetadata resource : resources) {
			executeWithErrorHandling(
				"apply resource from " + sourceDescription, () -> {
					applyResource(resource);
					return null;
				}
			);
		}

		return resources.size();
	}

	private boolean isCrdEstablished(CustomResourceDefinition crd) {
		if (crd == null || crd.getStatus() == null || crd.getStatus().getConditions() == null) {
			return false;
		}

		return crd.getStatus().getConditions().stream()
			.anyMatch(condition ->
				"Established".equals(condition.getType()) && "True".equals(condition.getStatus())
			);
	}

	private void applyResource(HasMetadata resource) {
		if (resource instanceof GenericKubernetesResource genericResource) {
			applyGenericResource(genericResource);
			return;
		}

		String namespace = resource.getMetadata() != null ? resource.getMetadata().getNamespace() : null;
		if (namespace != null && !namespace.isBlank()) {
			client.resource(resource).inNamespace(namespace).createOr(NonDeletingOperation::update);
			return;
		}

		client.resource(resource).createOr(NonDeletingOperation::update);
	}

	private void applyGenericResource(GenericKubernetesResource resource) {
		ResourceDefinitionContext context = K8sClientHelper.resolveResourceDefinitionContext(client, resource.getKind());
		var resourceClient = client.genericKubernetesResources(context);
		String namespace = resource.getMetadata() != null ? resource.getMetadata().getNamespace() : null;

		if (namespace != null && !namespace.isBlank()) {
			resourceClient.inNamespace(namespace).resource(resource).createOr(NonDeletingOperation::update);
			return;
		}

		resourceClient.resource(resource).createOr(NonDeletingOperation::update);
	}

	private static List<File> listYamlFiles(File directory) throws IOException {
		try (Stream<Path> paths = Files.walk(directory.toPath())) {
			return paths.filter(Files::isRegularFile)
						.map(Path::toFile)
						.filter(file -> file.getName().endsWith(".yaml") || file.getName().endsWith(".yml"))
						.sorted(Comparator.comparing(File::getAbsolutePath))
						.toList();
		}
	}

	private List<HasMetadata> loadYamlItems(InputStream stream, String sourceDescription) {
		try (stream) {
			return client.load(stream).items();
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to close YAML input stream for " + sourceDescription, e);
		}
	}

	/**
	 * Adds labels to a resource in the default namespace.
	 *
	 * @param resource  resource type, e.g. {@code node}
	 * @param name      resource name
	 * @param keyValues labels to set
	 */
	public void label(String resource, String name, Tuple<?, ?>... keyValues) {
		label(resource, name, "", keyValues);
	}

	/**
	 * Adds labels to a resource.
	 *
	 * @param resource  resource type, e.g. {@code node}
	 * @param name      resource name
	 * @param namespace namespace of the resource; empty means the default namespace
	 * @param keyValues labels to set
	 */
	public void label(String resource, String name, String namespace, Tuple<?, ?>... keyValues) {
		if (keyValues == null || keyValues.length == 0) {
			throw new IllegalArgumentException("Missing key-value-pairs");
		}

		log.debug("Labeling {}/{} in namespace {}", resource, name, namespace);

		Map<String, String> labelsToAdd = new HashMap<>();
		for (Tuple<?, ?> tuple : keyValues) {
			labelsToAdd.put(String.valueOf(tuple.getFirst()), String.valueOf(tuple.getSecond()));
		}

		executeWithErrorHandling(
			"label " + resource + "/" + name, () -> {
				Resource<? extends HasMetadata> resourceClient = K8sClientHelper.getResourceClient(
					client,
					resource,
					name,
					resolveNamespace(namespace)
				);
				applyLabelChanges(resourceClient, resource, name, labelsToAdd, List.of());
				return null;
			}
		);

		log.debug("Labels updated successfully");
	}

	/**
	 * Fetches the resource behind {@code resourceClient}, applies the given label additions/removals
	 * and writes it back. Kept as a generic helper (rather than inline in {@link #label}) because
	 * {@code io.fabric8.kubernetes.client.dsl.Resource#replace} requires the exact type returned by
	 * {@code Resource#get}; a wildcard-typed local variable can't satisfy that across two separate
	 * calls due to Java's per-expression wildcard capture, whereas a type variable bound once for the
	 * whole method invocation can.
	 */
	private static <T extends HasMetadata> void applyLabelChanges(
		Resource<T> resourceClient,
		String resource,
		String name,
		Map<String, String> labelsToAdd,
		List<String> labelsToRemove) {
		T existingResource = resourceClient.get();

		if (existingResource == null) {
			throw new IllegalStateException("Resource " + resource + "/" + name + " not found");
		}

		Map<String, String> existingLabels = existingResource.getMetadata().getLabels();
		if (existingLabels == null) {
			existingLabels = new HashMap<>();
		} else {
			existingLabels = new HashMap<>(existingLabels); // ensure mutable
		}

		for (String key : labelsToRemove) {
			existingLabels.remove(key);
		}
		existingLabels.putAll(labelsToAdd);

		existingResource.getMetadata().setLabels(existingLabels);
		resourceClient.patch(existingResource);
	}

	/**
	 * Removes the given labels from all nodes in the cluster.
	 *
	 * @param keys label keys to remove
	 */
	public void removeLabelsFromAllNodes(String... keys) {
		NodeList nodes = client.nodes().list();
		if (nodes == null || nodes.getItems() == null) {
			return;
		}

		for (Node node : nodes.getItems()) {
			if (node.getMetadata() != null && node.getMetadata().getName() != null) {
				removeLabels("node", node.getMetadata().getName(), "", keys);
			}
		}
	}

	private void removeLabels(String resource, String name, String namespace, String... keys) {
		executeWithErrorHandling(
			"remove labels from " + resource + "/" + name, () -> {
				Resource<? extends HasMetadata> resourceClient = K8sClientHelper.getResourceClient(
					client,
					resource,
					name,
					resolveNamespace(namespace)
				);
				applyLabelChanges(resourceClient, resource, name, Map.of(), List.of(keys));
				return null;
			}
		);
	}

	/**
	 * Patches a resource using the default patch type.
	 *
	 * @param resource  resource type, e.g. {@code service}
	 * @param name      resource name
	 * @param namespace namespace of the resource; empty means the default namespace
	 * @param yaml      patch content as nested map
	 */
	public void patch(String resource, String name, String namespace, Map<String, Object> yaml) {
		patch(resource, name, namespace, "", yaml);
	}

	/**
	 * Patches a resource.
	 *
	 * @param resource  resource type, e.g. {@code service}
	 * @param name      resource name
	 * @param namespace namespace of the resource; empty means the default namespace
	 * @param type      patch type: {@code merge}, {@code json-merge}, {@code strategic} or {@code json}
	 * @param yaml      patch content as nested map
	 */
	public void patch(String resource, String name, String namespace, String type, Map<String, Object> yaml) {
		log.debug("Patching {}/{} in namespace {}", resource, name, namespace);

		PatchContext patchContext = K8sClientHelper.createPatchContext(type);
		String patchJson = Serialization.asJson(yaml);
		log.trace("Patch JSON: {}", patchJson);

		executeWithErrorHandling(
			"patch " + resource + "/" + name, () -> {
				Resource<? extends HasMetadata> resourceClient = K8sClientHelper.getResourceClient(
					client,
					resource,
					name,
					resolveNamespace(namespace)
				);
				resourceClient.patch(patchContext, patchJson);
				return null;
			}
		);

		log.debug("Resource {}/{} patched successfully", resource, name);
	}

	/**
	 * Deletes all resources of a type matching the given label selectors. Failures are logged, not
	 * thrown, since the resources may not exist.
	 *
	 * @param resource  resource type, e.g. {@code secret}
	 * @param namespace namespace to delete in; empty means the default namespace
	 * @param selectors label key-value pairs the resources must match
	 */
	public void delete(String resource, String namespace, Tuple<?, ?>... selectors) {
		log.debug("Deleting {} in namespace {} with selectors", resource, namespace);

		Map<String, String> labels = new HashMap<>();
		if (selectors != null) {
			for (Tuple<?, ?> tuple : selectors) {
				labels.put(String.valueOf(tuple.getFirst()), String.valueOf(tuple.getSecond()));
			}
		}

		try {
			K8sClientHelper.deleteResourcesByType(client, resource, resolveNamespace(namespace), labels);
			log.debug("Resources deleted successfully");
		} catch (Exception e) {
			log.warn("Failed to delete resources (may not exist): {}", e.getMessage());
		}
	}

	/**
	 * Deletes a single resource by name. Failures are logged, not thrown, since the resource may not
	 * exist.
	 *
	 * @param resource  resource type, e.g. {@code secret}
	 * @param namespace namespace of the resource; empty means the default namespace
	 * @param name      resource name
	 */
	public void delete(String resource, String namespace, String name) {
		log.debug("Deleting {}/{} in namespace {}", resource, name, namespace);

		try {
			Resource<? extends HasMetadata> resourceClient = K8sClientHelper.getResourceClient(
				client,
				resource,
				name,
				resolveNamespace(namespace)
			);
			resourceClient.delete();
			log.debug("Resource {}/{} deleted successfully", resource, name);
		} catch (Exception e) {
			log.warn("Failed to delete resource (may not exist): {}", e.getMessage());
		}
	}

	/**
	 * Runs a temporary pod, waits for completion, returns its logs and removes the pod afterwards.
	 * The pod is always configured with {@code restartPolicy: Never}.
	 *
	 * @param pod pod definition to run
	 * @return logs written by the completed pod
	 */
	public String runTemporaryPod(Pod pod) {
		String name = pod.getMetadata().getName();
		String resolvedNamespace = resolveNamespace(pod.getMetadata().getNamespace());
		Pod temporaryPod = new PodBuilder(pod).editMetadata()
									   .withNamespace(resolvedNamespace)
									   .endMetadata()
									   .editOrNewSpec()
									   .withRestartPolicy("Never")
									   .endSpec()
									   .build();

		log.debug("Running temporary pod {} in namespace {}", name, resolvedNamespace);
		Pod createdPod = executeWithErrorHandling(
			"run temporary pod " + name, () -> client.pods()
											.inNamespace(resolvedNamespace)
											.resource(temporaryPod)
											.create()
		);

		log.debug("Temporary pod {} created successfully", name);
		return K8sClientHelper.collectCompletedPodLogsAndDelete(
			client,
			createdPod.getMetadata().getName(),
			resolvedNamespace,
			defaultRetries,
			sleepTimeMillis,
			this
		);
	}

	/**
	 * Lists custom resources of the given type across all namespaces.
	 *
	 * @param resource custom resource type, resolved via API discovery
	 * @return namespace/name pairs of all found resources; empty when the type is unknown or listing
	 * fails
	 */
	public List<CustomResource> getCustomResource(String resource) {
		log.debug("Getting custom resources of type {}", resource);

		try {
			Map<String, Object> match = K8sClientHelper.findApiResourceViaDiscovery(
				client,
				resource.toLowerCase(Locale.ROOT),
				resource
			);
			ResourceDefinitionContext context = new ResourceDefinitionContext.Builder().withGroup((String) match.get(
																						   "group"))
																					   .withVersion((String) match.get(
																						   "version"))
																					   .withKind((String) match.get(
																						   "kind"))
																					   .withPlural((String) match.get(
																						   "plural"))
																					   .withNamespaced((Boolean) match.get(
																						   "namespaced"))
																					   .build();

			// `apiClient`'s type is a long nested generic (MixedOperation<GenericKubernetesResource,
			// GenericKubernetesResourceList, Resource<GenericKubernetesResource>>); spelling it out
			// would hurt readability more than `var` costs, so it's kept as `var` deliberately.
			var apiClient = client.genericKubernetesResources(context);
			GenericKubernetesResourceList resourceList = apiClient.inAnyNamespace().list();

			if (resourceList == null || resourceList.getItems() == null) {
				return Collections.emptyList();
			}

			return resourceList.getItems().stream().map(K8sClient::toCustomResource).toList();
		} catch (Exception e) {
			log.warn("Failed to get custom resources: {}", e.getMessage());
			return Collections.emptyList();
		}
	}

	private static CustomResource toCustomResource(GenericKubernetesResource item) {
		Map<String, Object> metadata = item.getMetadata() != null ? Serialization.unmarshal(
			Serialization.asJson(item.getMetadata()),
			MAP_TYPE
		) : Collections.emptyMap();
		String ns = metadata.containsKey("namespace") ? String.valueOf(metadata.get("namespace")) : "";
		String name = metadata.containsKey("name") ? String.valueOf(metadata.get("name")) : "";
		return new CustomResource(ns, name);
	}

	/**
	 * Reads an annotation from a resource in the default namespace.
	 *
	 * @param resource resource type, e.g. {@code service}
	 * @param name     resource name
	 * @param key      annotation key to read
	 * @return the annotation value; may be null when the annotation is not set
	 */
	public String getAnnotation(String resource, String name, String key) {
		return getAnnotation(resource, name, key, "");
	}

	/**
	 * Reads an annotation from a resource.
	 *
	 * @param resource  resource type, e.g. {@code service}
	 * @param name      resource name
	 * @param key       annotation key to read
	 * @param namespace namespace of the resource; empty means the default namespace
	 * @return the annotation value; may be null when the annotation is not set
	 */
	public String getAnnotation(String resource, String name, String key, String namespace) {
		log.debug("Getting annotation {} from {}/{} in namespace {}", key, resource, name, namespace);

		Resource<? extends HasMetadata> resourceClient = K8sClientHelper.getResourceClient(
			client,
			resource,
			name,
			resolveNamespace(namespace)
		);
		HasMetadata k8sResource = resourceClient.get();

		if (k8sResource == null) {
			throw new IllegalStateException("Resource " + resource + "/" + name + " not found");
		}

		Map<String, String> annotations = k8sResource.getMetadata().getAnnotations();
		if (annotations == null) {
			throw new IllegalStateException("No annotations found on resource " + resource + "/" + name);
		}

		String value = annotations.get(key);
		log.debug("getAnnotation returns = {}", value);
		return value;
	}

	/**
	 * Returns the name of the current kubeconfig context.
	 *
	 * @return the context name, or a placeholder when no context is set
	 */
	public String getCurrentContext() {
		try {
			NamedContext currentContext = client.getConfiguration().getCurrentContext();
			String context = currentContext != null ? currentContext.getName() : null;
			return context != null ? context : "(current context not set)";
		} catch (Exception e) {
			log.trace("Failed to get current context: {}", e.getMessage());
			return "(current context not set)";
		}
	}

	/**
	 * Waits for a resource to reach a phase using default timeout and check interval.
	 *
	 * @param resourceType resource type, e.g. {@code pod}
	 * @param resourceName resource name
	 * @param namespace    namespace of the resource; empty means the default namespace
	 * @param desiredPhase phase to wait for, e.g. {@code Running}
	 */
	public void waitForResourcePhase(String resourceType, String resourceName, String namespace, String desiredPhase) {
		waitForResourcePhase(
			resourceType,
			resourceName,
			namespace,
			desiredPhase,
			DEFAULT_TIMEOUT_SECONDS,
			DEFAULT_CHECK_INTERVAL_SECONDS
		);
	}

	/**
	 * Waits for a resource to reach a phase, polling in fixed intervals until the timeout expires.
	 *
	 * @param resourceType         resource type, e.g. {@code pod}
	 * @param resourceName         resource name
	 * @param namespace            namespace of the resource; empty means the default namespace
	 * @param desiredPhase         phase to wait for, e.g. {@code Running}
	 * @param timeoutSeconds       maximum time to wait before failing
	 * @param checkIntervalSeconds pause between phase checks
	 */
	public void waitForResourcePhase(
		String resourceType,
		String resourceName,
		String namespace,
		String desiredPhase,
		int timeoutSeconds,
		int checkIntervalSeconds) {
		K8sClientHelper.validateWaitForResourcePhaseParams(
			resourceType,
			resourceName,
			namespace,
			desiredPhase,
			timeoutSeconds,
			checkIntervalSeconds
		);

		log.debug("Waiting for {}/{} to reach phase {}", resourceType, resourceName, desiredPhase);

		long startTime = System.currentTimeMillis();
		long endTime = startTime + ((long) timeoutSeconds * MILLIS_PER_SECOND);

		while (System.currentTimeMillis() < endTime) {
			if (hasReachedPhase(resourceType, resourceName, namespace, desiredPhase)) {
				log.debug(
					"Resource {}/{} in namespace {} reached the desired phase: {}",
					resourceType,
					resourceName,
					namespace,
					desiredPhase
				);
				return;
			}

			try {
				Thread.sleep((long) checkIntervalSeconds * MILLIS_PER_SECOND);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new RuntimeException("Interrupted while waiting for resource phase", e);
			}
		}

		throw new IllegalStateException("Timeout reached. Resource " + resourceType + "/" + resourceName + " in namespace " + namespace + " did not reach the desired phase: " + desiredPhase + " within " + timeoutSeconds + " seconds.");
	}

	private boolean hasReachedPhase(String resourceType, String resourceName, String namespace, String desiredPhase) {
		try {
			Resource<? extends HasMetadata> resourceClient = K8sClientHelper.getResourceClient(
				client,
				resourceType,
				resourceName,
				resolveNamespace(namespace)
			);
			HasMetadata resource = resourceClient.get();
			if (resource == null) {
				return false;
			}

			String phase = extractPhase(resource);
			if (desiredPhase.equals(phase)) {
				return true;
			}

			log.debug("Current phase: {}. Waiting for phase: {}...", phase, desiredPhase);
			return false;
		} catch (Exception e) {
			log.trace("Error checking resource phase: {}", e.getMessage());
			return false;
		}
	}

	private static String extractPhase(HasMetadata resource) {
		if (resource instanceof Pod pod) {
			return pod.getStatus() != null ? pod.getStatus().getPhase() : null;
		}

		// Generic / Custom Resources
		Map<String, Object> status = Serialization.unmarshal(Serialization.asJson(resource), MAP_TYPE);
		Map<String, Object> statusMap = MapUtils.asStringObjectMap(status.get("status"));
		return statusMap != null ? (String) statusMap.get("phase") : null;
	}

	private <T> T waitForResourceWithRetry(String resourceDescription, Supplier<T> fetchSupplier) {
		int tryCount = 0;
		T result = null;

		while (result == null && tryCount < defaultRetries) {
			try {
				result = fetchSupplier.get();
			} catch (Exception e) {
				log.trace("Error fetching {}: {}", resourceDescription, e.getMessage());
			}

			if (result == null) {
				tryCount++;
				log.debug("Still waiting for {}... (try {}/{})", resourceDescription, tryCount, defaultRetries);
				try {
					Thread.sleep(sleepTimeMillis);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new RuntimeException("Interrupted while waiting", e);
				}
			}
		}

		if (result == null) {
			throw new IllegalStateException("Failed to retrieve " + resourceDescription + " after " + defaultRetries + " retries");
		}

		return result;
	}

	private static <T> T executeWithErrorHandling(String operation, Supplier<T> supplier) {
		try {
			return supplier.get();
		} catch (Exception e) {
			throw new RuntimeException("Failed to " + operation + ": " + e.getMessage(), e);
		}
	}

	private static String resolveNamespace(String namespace) {
		return namespace != null && !namespace.isEmpty() ? namespace : DEFAULT_NAMESPACE;
	}

	/**
	 * Returns the namespace the client currently operates in.
	 *
	 * @return the current namespace from the kubeconfig context
	 */
	public String getCurrentNamespace() {
		return this.client.getNamespace();
	}

	private boolean runInOpenshift() {
		return this.gopConfig != null && this.gopConfig.getApplication() != null && this.gopConfig.getApplication()
																								  .getOpenshift();
	}

	/**
	 * Namespace/name coordinate of a custom resource as returned by {@link #getCustomResource}.
	 *
	 * @param namespace namespace the resource lives in; empty for cluster-scoped resources
	 * @param name      name of the resource
	 */
	public record CustomResource(
		String namespace,

		String name
	) {
	}

	/**
	 * Thrown when a custom resource type cannot be resolved via Kubernetes API discovery.
	 */
	public static class KubernetesApiResourceNotFoundException extends RuntimeException {
		/**
		 * Creates the exception for the given unresolvable type.
		 *
		 * @param resourceType the custom resource type that could not be found
		 */
		public KubernetesApiResourceNotFoundException(String resourceType) {
			super("No API resource found for custom resource type '" + resourceType + "'");
		}
	}
}
