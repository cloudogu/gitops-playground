package com.cloudogu.gitops.infrastructure.kubernetes.api;

import io.fabric8.kubernetes.api.model.ListMeta;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionList;

final class StrictCustomResourceDefinitionList extends CustomResourceDefinitionList {

	public StrictCustomResourceDefinitionList() {
		// Fabric8 normally supplies kind, apiVersion and empty items even when the response omits them.
		super(null, null, null, null);
	}

	boolean isComplete() {
		ListMeta metadata = getMetadata();
		return "CustomResourceDefinitionList".equals(getKind()) && "apiextensions.k8s.io/v1".equals(getApiVersion())
			&& getItems() != null && metadata != null
			&& (metadata.getContinue() == null || metadata.getContinue().isEmpty())
			&& (metadata.getRemainingItemCount() == null || metadata.getRemainingItemCount() == 0);
	}
}
