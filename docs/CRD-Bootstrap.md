# CRDs for Ingress, Monitoring and External Secrets Operator

The GitOps Playground (GOP) prepares the CRDs for enabled tools before deploying those tools. These include the Gateway API bundle for Ingress, five Prometheus Operator CRDs for Monitoring, and the CRDs from the rendered ESO chart.

| Setting | Explicit bootstrap behavior | CRD permissions for the GOP identity |
| --- | --- | --- |
| `application.skipCrds: false` (default) | GOP reads each CRD by name. It creates missing CRDs and reuses existing CRDs with their spec, labels and annotations intact. In both cases, GOP waits for `Established=True`. | `get`, plus `create` for missing CRDs |
| `application.skipCrds: true` (`--skip-crds`) | GOP skips the bootstrap, including all CRD checks. The platform must provide the required CRDs before tool deployment. | No CRD permissions required for this bootstrap |

GOP skips the bootstrap for disabled tools. Subsequent runs use the same cluster-scoped CRDs, even with a different namespace prefix. If Kubernetes returns `409 AlreadyExists` because another client created the CRD concurrently, GOP reads it again and waits for it to become established. If a GET request is denied, the bootstrap stops.

## Gateway API admission policies

With Ingress enabled and `application.skipCrds: false`, GOP loads the pinned Gateway API standard bundle (currently `v1.6.1`) once during bootstrap. Air-gapped installations use the copy shipped with the Traefik chart in the local Helm chart folder (`charts/traefik/crds/gateway-api-standard-install.yaml`; the folder is set via `LOCAL_HELM_CHART_FOLDER` and preset in the official image). Before creating any CRD, GOP lists all cluster CRDs and checks for the group `gateway.networking.k8s.io`.

| Initial state | Bootstrap behavior |
| --- | --- |
| Any Gateway API CRD exists | GOP preserves existing CRDs, creates missing bundle CRDs and continues deployment. It skips both admission resources, including on repeat runs and when only an experimental CRD outside the bundle exists. |
| The group is empty but the policy or binding exists | GOP bootstraps the CRDs and leaves both admission resources alone, including a missing partner. |
| The group is empty and both admission resources are absent | GOP validates the pair from the bundle. If this run creates every bundle CRD and all are established, it creates the `ValidatingAdmissionPolicy` followed by the `ValidatingAdmissionPolicyBinding`, both named `safe-upgrades.gateway.networking.k8s.io`. |

If another client creates a bundle CRD during bootstrap, GOP adopts it and skips both admission resources. If another client wins the policy CREATE, GOP skips the binding. A concurrent binding is preserved. These skips allow Traefik deployment to continue in both Argo CD operating modes. With Ingress disabled or CRDs skipped, GOP skips the entire Gateway bootstrap.

The GOP identity needs cluster-wide `list` on `customresourcedefinitions.apiextensions.k8s.io` in addition to the CRD permissions above. Check with `kubectl auth can-i list customresourcedefinitions.apiextensions.k8s.io` (on OpenShift: `oc auth can-i ...`). Installing the optional upgrade protection on an empty Gateway API group requires `get` and `create` on the policy and binding. The bootstrap uses no update, patch or delete permissions on these resources.

If Kubernetes returns HTTP 403 for an admission GET or CREATE, GOP logs the denied operation and continues the rollout. A denied GET skips both admission resources and GOP still bootstraps the CRDs. A denied policy CREATE skips the binding. A denied binding CREATE leaves the newly created policy in place.

CRD permissions remain mandatory. A failed CRD operation, an incomplete response, any other admission API error, or an invalid admission pair on the installation path stops the rollout. Successful creates persist. Later runs do not repair partial installations. Existing admission rules can still block CRD creation or updates. Existing installations without the upgrade guard can remain unprotected, and GOP does not upgrade an older guard.

Coordinate cluster-wide installations and upgrades with the platform administrators. The LIST and subsequent creates are separate operations. Another client can add a CRD outside the bundle or change admission configuration between them. CRD and policy updates, compatibility assessment and repair belong to the separate update process.

## Upgrades and compatibility

The bootstrap preserves existing CRDs during tool or chart upgrades. Coordinate any required CRD upgrades with the platform administrators. `Established=True` confirms that the CRD is registered. GOP does not check which API versions the CRD serves for the tool or whether its schema is compatible. A missing version may only become apparent during an Argo CD sync or when the operator processes a resource.

## Argo CD and ESO

In Argo CD operator mode (`--argocd-operator`, see [Argo CD](Applications.md#argo-cd)), GOP sets `crds.enabled: false` for the Monitoring chart and `installCRDs: false` for the ESO chart by default. Explicit Helm values can override these defaults and take effect on the first sync. Coordinate cluster-wide changes with the platform administrators. The bootstrap permissions listed above apply only to this GOP step.

Even with `installCRDs: false`, the ESO certificate controller can change the Service reference or the CA bundle on selected existing CRDs that use a conversion webhook. This controller action takes place after the GOP bootstrap and is outside its scope. Sharing a central ESO installation and potential conflicts between installations are not covered on this page.
