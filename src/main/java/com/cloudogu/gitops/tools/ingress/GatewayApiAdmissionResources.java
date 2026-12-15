package com.cloudogu.gitops.tools.ingress;

import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingAdmissionPolicy;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingAdmissionPolicyBinding;

import java.util.List;

record GatewayApiAdmissionResources(ValidatingAdmissionPolicy policy, ValidatingAdmissionPolicyBinding binding) {

	static GatewayApiAdmissionResources from(List<HasMetadata> bundle, String name, String source) {
		ValidatingAdmissionPolicy policy = select(bundle, ValidatingAdmissionPolicy.class, name, source);
		if (policy.getSpec() == null || policy.getSpec().getMatchConstraints() == null) {
			throw new IllegalArgumentException("Invalid match constraints for Gateway API policy %s in %s".formatted(name, source));
		}
		ValidatingAdmissionPolicyBinding binding = select(bundle, ValidatingAdmissionPolicyBinding.class, name, source);
		if (binding.getSpec() == null || !name.equals(binding.getSpec().getPolicyName())
			|| binding.getSpec().getValidationActions() == null || binding.getSpec().getValidationActions().isEmpty()) {
			throw new IllegalArgumentException("Invalid binding for Gateway API policy %s in %s".formatted(name, source));
		}
		return new GatewayApiAdmissionResources(policy, binding);
	}

	private static <T extends HasMetadata> T select(List<HasMetadata> bundle, Class<T> type, String name, String source) {
		List<T> matches = bundle.stream()
			.filter(type::isInstance)
			.filter(resource -> "admissionregistration.k8s.io/v1".equals(resource.getApiVersion()))
			.filter(resource -> resource.getMetadata() != null && name.equals(resource.getMetadata().getName()))
			.map(type::cast)
			.toList();
		if (matches.size() != 1) {
			throw new IllegalArgumentException("Expected one %s named %s in %s, found %d"
				.formatted(type.getSimpleName(), name, source, matches.size()));
		}
		return matches.getFirst();
	}
}
