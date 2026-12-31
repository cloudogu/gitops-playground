# GitOps Playground

[![Playground features](images/gitops-playground-features.drawio.svg)](https://cdn.jsdelivr.net/gh/cloudogu/gitops-playground@main/docs/images/gitops-playground-features.drawio.svg "View full size")

Create a complete GitOps-based operational stack with all the tools you need for an internal developer platform, on your
machine, in your datacenter or in the cloud!

* __Deployment__: GitOps via Argo CD with a ready-to-use [repo structure](Applications.md#argo-cd)
* __Monitoring__: [Prometheus and Grafana](Applications.md#monitoring-tools)
* __Secrets__ Management:  [Vault and External Secrets Operator](Applications.md#secrets-management-tools)
* __Notifications__/Alerts: Grafana and ArgoCD can be predefined with either an external mailserver.
* __Pipelines__: Example applications using [Jenkins](Applications.md#jenkins) with
  the [gitops-build-lib](https://github.com/cloudogu/gitops-build-lib)
  and [SCM-Manager](Applications.md#scm-manager)
* __Ingress__ Controller: [ingress](https://traefik.github.io/charts)
* __Certificate__ Management: [cert-manager](https://cert-manager.io/)
* [Content Loader](content-loader/content-loader.md): Completely customize what is pushed to Git during
  installation.
  This allows for adding your own end-user or IDP apps, creating repos, adding Argo CD tenants, etc.
* Runs on:
    * local cluster (try it [with only one command](#tldr)),
    * in the public cloud,
    * and even air-gapped environments.

The gitops-playground is derived from our experiences
in [consulting](https://platform.cloudogu.com/consulting/kubernetes-und-gitops/?mtm_campaign=gitops-playground&mtm_kwd=consulting&mtm_source=github&mtm_medium=link),
operating our internal developer platform (IDP)
at [Cloudogu](https://cloudogu.com/?mtm_campaign=gitops-playground&mtm_kwd=cloudogu&mtm_source=github&mtm_medium=link)
and is used in
our [GitOps trainings](https://platform.cloudogu.com/en/trainings/gitops-continuous-operations/?mtm_campaign=gitops-playground&mtm_kwd=training&mtm_source=github&mtm_medium=link).

No need to read lots of books and operator docs, getting familiar with CLIs,
ponder about GitOps Repository folder structures and promotion to different environments, etc.
The GitOps Playground is a pre-configured environment to see GitOps in motion, including more advanced use cases like
notifications, monitoring and secret management.

We aim to be compatible with various environments, we even run in an air-gapped networks.

## TL;DR

You can try the GitOps Playground on a local Kubernetes cluster by running a single command:

```shell
bash <(curl -s \
  https://raw.githubusercontent.com/cloudogu/gitops-playground/main/scripts/init-cluster.sh) \
  && docker run --rm -t --pull=always \
    -v ~/.config/k3d/kubeconfig-gitops-playground.yaml:/home/.kube/config \
    --net=host \
    ghcr.io/cloudogu/gitops-playground --profile=full
```

This will install the gop-platform with the profile full to showcase most of the features. To learn more about profiles,
see [Profiles](#profiles)

Note that on some linux distros like debian do not support subdomains of localhost.
There you might have to use `--base-url=http://local.gd`
(see [local ingresses](Deploy-Ingress-Controller.md#local-ingresses)).

We recommend running this command as an unprivileged user, that is inside
the [docker group](https://docs.docker.com/engine/install/linux-postinstall/#manage-docker-as-a-non-root-user).

## Profiles

GOP includes some pre-defined profiles for easy usage, set `--profile=<profile-name>` to start GOP with your desired
profile.

Current existing profiles for argocd in non-operator mode:
| Profile | Features | Use-Case |
|------------------|------------------------------------------|--------------------------------------|
| minimal | Argo-cd, SCM-Manager | quick start to get going with gitops |
| content-examples | Argo-cd, SCM-Manager, Jenkins, Petclinic | demo a complete developer workflow |
| full | all available features | showcase a full-fledged IDP |

The following profiles require the ArgoCD operator to be installed in your cluster first:
| Profile | Features | Use-Case |
|---------------------------|------------------------------------------|----------------------------------------------------------------------|
| operator-minimal | Argo-cd, SCM-Manager | minimal example for an operator based gitops-stack |
| operator-content-examples | Argo-cd, Jenkins, SCM-Manager, Petclinic | demo a complete developer workflow in an operator based gitops-stack |
| operator-full | all available features | showcase a full-fledged cloud-native IDP with an operator |
| operator-mandants | special multi-tenant setup | see what a multi-tenant, operator based deployment could look like |
