package com.cloudogu.gitops.infrastructure.kubernetes.api;

import io.fabric8.kubernetes.api.model.ListMeta;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionList;

import java.io.Serial;

final class StrictCustomResourceDefinitionList extends CustomResourceDefinitionList {

	@Serial
	private static final long serialVersionUID = 1L;

	public StrictCustomResourceDefinitionList() {
		// Fabric8 normally supplies kind, apiVersion and empty items even when the response omits them.
		super(null, null, null, null);
	}

	boolean isComplete() {
		return "CustomResourceDefinitionList".equals(getKind()) && "apiextensions.k8s.io/v1".equals(getApiVersion())
			&& getItems() != null && isLastPage(getMetadata());
	}

	private static boolean isLastPage(ListMeta metadata) {
		if (metadata == null) {
			return false;
		}
		return (metadata.getContinue() == null || metadata.getContinue().isEmpty())
			&& (metadata.getRemainingItemCount() == null || metadata.getRemainingItemCount() == 0);
	}
}
