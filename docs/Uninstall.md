# Uninstall

## Local k3d cluster

These steps apply to a local k3d cluster created with `scripts/init-cluster.sh` (see [k3d](k3d.md)).

Delete the whole cluster, including everything GOP installed:

```shell
k3d cluster delete gitops-playground
```

If you also want to remove k3d itself:

```shell
rm $HOME/.local/bin/k3d
```

## Existing clusters

There are no instructions yet for removing GOP from an existing cluster, for example on OpenShift or a shared cluster.
Note that CRDs are cluster-wide and may be used by other installations. GOP never deletes CRDs during bootstrap
(see [CRDs for Ingress, Monitoring and External Secrets Operator](CRD-Bootstrap.md)).
