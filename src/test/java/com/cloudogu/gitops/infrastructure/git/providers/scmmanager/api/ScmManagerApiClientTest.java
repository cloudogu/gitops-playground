package com.cloudogu.gitops.infrastructure.git.providers.scmmanager.api;

import com.cloudogu.gitops.config.Credentials;
import com.cloudogu.gitops.infrastructure.git.providers.scmmanager.Permission;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import retrofit2.Call;

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class ScmManagerApiClientTest {

	@RegisterExtension
	static final WireMockExtension wireMock = WireMockExtension.newInstance()
															   .options(wireMockConfig().dynamicPort())
															   .build();

	private final ScmManagerApiClient client = new ScmManagerApiClient(
		wireMock.baseUrl() + "/scm/api/",
		new Credentials("user", "pass"),
		false
	);

	@Test
	void serializesRepositoryAsJson() {
		wireMock.stubFor(post(urlPathEqualTo("/scm/api/v2/repositories/")).willReturn(aResponse().withStatus(201)));

		ScmManagerApiClient.handleApiResponse(client.repositoryApi().create(new Repository("ns", "repo", "a description"), true));

		wireMock.verify(1, postRequestedFor(urlEqualTo("/scm/api/v2/repositories/?initialize=true"))
			.withHeader("Content-Type", equalTo("application/vnd.scmm-repository+json;v=2"))
			.withRequestBody(equalToJson("""
				{"name": "repo", "namespace": "ns", "type": "git", "contact": null, "description": "a description"}
				""", false, true)));
	}

	@Test
	void serializesPermissionRecordAsJson() {
		wireMock.stubFor(post(urlPathEqualTo("/scm/api/v2/repositories/ns/repo/permissions/")).willReturn(aResponse().withStatus(201)));

		ScmManagerApiClient.handleApiResponse(client.repositoryApi()
													.createPermission("ns", "repo", new Permission("jane", Permission.Role.WRITE, true)));

		wireMock.verify(1, postRequestedFor(urlPathEqualTo("/scm/api/v2/repositories/ns/repo/permissions/"))
			.withHeader("Content-Type", equalTo("application/vnd.scmm-repositoryPermission+json"))
			.withRequestBody(equalToJson("""
				{"name": "jane", "role": "WRITE", "groupPermission": true, "verbs": []}
				""")));
	}

	@Test
	void serializesUserWithLinksProperty() {
		wireMock.stubFor(post(urlPathEqualTo("/scm/api/v2/users")).willReturn(aResponse().withStatus(201)));
		ScmManagerUser user = new ScmManagerUser();
		user.setName("jane");
		user.setDisplayName("Jane Doe");
		user.setMail("jane@example.com");
		user.setPassword("secret");

		ScmManagerApiClient.handleApiResponse(client.usersApi().addUser(user));

		wireMock.verify(1, postRequestedFor(urlPathEqualTo("/scm/api/v2/users"))
			.withHeader("Content-Type", equalTo("application/vnd.scmm-user+json;v=2"))
			.withRequestBody(equalToJson("""
				{
				  "name": "jane",
				  "displayName": "Jane Doe",
				  "mail": "jane@example.com",
				  "external": false,
				  "password": "secret",
				  "active": true,
				  "_links": {}
				}
				""")));
	}

	@Test
	void serializesMapBodies() {
		wireMock.stubFor(put(urlPathEqualTo("/scm/api/v2/users/jane/password")).willReturn(aResponse().withStatus(204)));
		wireMock.stubFor(put(urlPathEqualTo("/scm/api/v2/users/jane/permissions")).willReturn(aResponse().withStatus(204)));

		ScmManagerApiClient.handleApiResponse(client.usersApi().overwritePassword("jane", Map.of("newPassword", "secret")));
		ScmManagerApiClient.handleApiResponse(client.usersApi().setPermissionForUser("jane", Map.of("permissions", List.of("repository:create:*"))));

		wireMock.verify(1, putRequestedFor(urlPathEqualTo("/scm/api/v2/users/jane/password"))
			.withRequestBody(equalToJson("{\"newPassword\": \"secret\"}")));
		wireMock.verify(1, putRequestedFor(urlPathEqualTo("/scm/api/v2/users/jane/permissions"))
			.withRequestBody(equalToJson("{\"permissions\": [\"repository:create:*\"]}")));
	}

	@Test
	void serializesNestedConfigMap() {
		wireMock.stubFor(put(urlPathEqualTo("/scm/api/v2/config")).willReturn(aResponse().withStatus(204)));

		ScmManagerApiClient.handleApiResponse(client.generalApi().setConfig(Map.of("baseUrl", "http://scm", "enabledXsrfProtection", false, "nested", Map.of("a", 1))));

		wireMock.verify(1, putRequestedFor(urlPathEqualTo("/scm/api/v2/config"))
			.withRequestBody(equalToJson("""
				{"baseUrl": "http://scm", "enabledXsrfProtection": false, "nested": {"a": 1}}
				""")));
	}

	@Test
	void acceptsConflictAsAlreadyExisting() {
		wireMock.stubFor(post(urlPathEqualTo("/scm/api/v2/repositories/")).willReturn(aResponse().withStatus(409)));

		Call<Void> call = client.repositoryApi().create(new Repository("ns", "repo"), false);

		assertDoesNotThrow(() -> ScmManagerApiClient.handleApiResponse(call));
	}

	@Test
	void failsOnErrorResponse() {
		wireMock.stubFor(delete(urlPathEqualTo("/scm/api/v2/repositories/ns/repo")).willReturn(aResponse().withStatus(403)));

		Call<Void> call = client.repositoryApi().delete("ns", "repo");

		assertThatThrownBy(() -> ScmManagerApiClient.handleApiResponse(call, "deleting repo"))
			.isInstanceOf(RuntimeException.class)
			.hasMessageContaining("HTTP Status: 403")
			.hasMessageContaining("deleting repo");
	}

	@Test
	void doesNotFailOnEmptyBodyForVoidCalls() {
		wireMock.stubFor(delete(urlPathEqualTo("/scm/api/v2/users/jane")).willReturn(aResponse().withStatus(204)));

		ScmManagerApiClient.handleApiResponse(client.usersApi().delete("jane"));

		wireMock.verify(1, deleteRequestedFor(urlPathEqualTo("/scm/api/v2/users/jane")));
	}
}
