# Developers

This document collects some information about things developers of the gop should know or
problems they might face when they try to run and test their changes.
It provides workarounds or solutions for the given issues.

## Disclaimer

The versions listed in this README may not always reflect the most current release.
Please be aware that newer versions may exist.
The versions are also specified in the `Config.java` file, so it is recommended to consult that file for the latest
version information.

## Table of contents

<!-- Update with `doctoc --notitle docs/Developers.md --maxlevel 4`. See https://github.com/thlorenz/doctoc -->
<!-- START doctoc generated TOC please keep comment here to allow auto update -->
<!-- DON'T EDIT THIS SECTION, INSTEAD RE-RUN doctoc TO UPDATE -->

- [Prerequisites](#prerequisites)
- [SCM technical users and repository permissions](#scm-technical-users-and-repository-permissions)
- [Testing](#testing)
    - [Unit-Tests](#unit-tests)
    - [Integration-Tests](#integration-tests)
- [Jenkins plugin installation issues](#jenkins-plugin-installation-issues)
    - [Solution](#solution)
    - [Updating all plugins](#updating-all-plugins)
- [Local development](#local-development)
- [Testing OIDC locally](#testing-oidc-locally)
    - [External OIDC providers](#external-oidc-providers)
- [Testing URL separator hyphens](#testing-url-separator-hyphens)
- [External registry for development](#external-registry-for-development)
- [Testing two registries](#testing-two-registries)
    - [Basic test](#basic-test)
    - [Proper test](#proper-test)
- [Testing Network Policies locally](#testing-network-policies-locally)
    - [Run GOP from the Docker image](#run-gop-from-the-docker-image)
- [Emulate an airgapped environment](#emulate-an-airgapped-environment)
    - [Setup cluster](#setup-cluster)
    - [Install the playground](#install-the-playground)
- [Notifications / E-Mail](#notifications--e-mail)
- [Troubleshooting](#troubleshooting)
    - [Using ingresses locally](#using-ingresses-locally)
- [Version info](#version-info)
- [Generate schema.json](#generate-schemajson)
- [Releasing](#releasing)
    - [Updating the GOP Helm chart](#updating-the-gop-helm-chart)
- [Installing ArgoCD Operator](#installing-argocd-operator)
    - [Prerequisites:](#prerequisites)
    - [Installation Script](#installation-script)
    - [Install ingress manually](#install-ingress-manually)

<!-- END doctoc generated TOC please keep comment here to allow auto update -->

## Prerequisites

- Java 25
- Maven
- Docker
- [k3d](https://k3d.io/)
- [kubectl](https://kubernetes.io/docs/tasks/tools/)
- [Helm](https://helm.sh/docs/intro/install/)
- [skopeo](https://github.com/containers/skopeo)
- [Golang](https://go.dev/doc/install) (only if you plan to use argo-cd operator)
- [yq](https://mikefarah.gitbook.io/yq/) (useful for debugging purposes)

To check if you have all necessary tools installed, run the following command. If you don't see any error messages, you
are good to go:

```bash
java -version && mvn -version && docker version && k3d version && kubectl version && helm version
```

## SCM technical users and repository permissions

The following names belong to different layers of the SCM integration and therefore intentionally describe different
concepts:

- `scm.scmManager.technicalUser.password` is defined in `ScmTenantSchema`. For an internal SCM-Manager it optionally
  overrides the password of the GOP-managed `<namePrefix>gitops` user; otherwise the resolved SCM provisioning password
  is used. With an external SCM-Manager, Jenkins reuses the existing
  SCM provisioning credentials (`scmManager.username/password` or the resolved Secret reference); a separate
  external technical user cannot be configured.
- `scm.gitlab.technicalUsername` is defined in the GitLab configuration. It identifies an existing GitLab technical user
  that GOP grants WRITE/Developer access to on provisioned repositories. GOP does not create or manage this GitLab
  account.
- `gopManagedTechnicalUsername` is an internal SCM-Manager value derived in `GitHandler` as `<namePrefix>gitops`. It
  marks the technical user whose account and repository permissions are owned by GOP.
- `GitProvider#getRepositoryPermissionUsername()` is a provider-layer hook used by
  `GitRepo#createRepositoryAndSetPermission()`. It returns the principal whose repository permissions GOP is allowed to
  manage; it is not another technical-user configuration value.

The provider behavior reflects this ownership boundary: internal SCM-Manager returns `gopManagedTechnicalUsername`,
external SCM-Manager returns no permission principal, and GitLab returns `technicalUsername`. Keeping these names
separate makes it explicit whether a value describes an identity or authorizes GOP to change repository permissions.

## Testing

1. There are integration tests implemented by Junit. Classes marked with 'IT' and the end.
2. Long running tests are marked with 'LongIT'.
3. Main Branch executes both, feature-branches only IT.

### Unit-Tests

```bash
mvn clean test
```

### Integration-Tests

```bash
# build the gop tests
./mvnw clean test-compile

# first create a fresh new cluster to test on:
./scripts/init-cluster.sh

# then deploy the gop with a predefined profile:
./mvnw exec:java -Dexec.arguments="--profile=<PROFILE>"

# run the integration tests and verify their results (avoid a silent "No tests to run")
./mvnw -B test-compile failsafe:integration-test failsafe:verify \
  -Dmicronaut.environments=<PROFILE> -DfailIfNoTests=true
```

where <PROFILES> can be one of:

- full
- full-netpols
- full-secrets
- full-external-vault
- full-external-vault-approle
- full-external-vault-kubernetes
- full-prefix
- content-examples
- operator-full
- operator-full-external-vault
- operator-full-external-vault-approle
- operator-full-external-vault-kubernetes
- operator-mandants

The `*-external-vault*` profiles require a prepared external test Vault. Depending on the selected authentication
method, they require an existing Vault token Secret, an AppRole SecretID stored in a Kubernetes Secret, or a Kubernetes
ServiceAccount with the appropriate RBAC permissions. See [External Vault](ExternalVault.md#local-k3d-test) for setup
instructions, operator profiles, and integration test commands.

Note: 'operator-*' profiles requires you to install the argo-cd operator in a fresh cluster _before_ deploying the gop.
This can be done by running:

```bash
make install-operator
```

## Jenkins plugin installation issues

We have had some issues with jenkins plugins in the past due to the installation of the latest versions.
Trying to overcome this issue we pinned all plugins within `scripts/jenkins/plugins/plugins.txt`.
These pinned plugins get downloaded within the docker build and saved into a folder as `.hpi` files. Later on
when configuring jenkins, we upload all the plugin files with the given version.

Turns out it does not completely circumvent this issue. In some cases jenkins updates these plugins automagically (as it
seems) when installing the pinned version fails at first or being installed when resolving dependencies.
This again may lead to a broken jenkins, where some of the automatically updated plugins have changes within their
dependencies. These dependencies than again are not updated but pinned and may cause issues.

Since solving this issue may require some additional deep dive into bash scripts we like to get rid of in the future, we
decided to give some hints how to easily solve the issue (and keep the plugins list up to date :]) instead of fixing it
with tremendous effort.

### Solution

* Determine the plugins that cause the issue
    * inspecting the logs of the jenkins-pod
    * jenkins-ui (http://localhost:9090/manage)

![Jenkins-UI with broken plugins](images/example-plugin-install-fail.png)

* Fix conflicts by updating the plugins with compatible versions
    * Update all plugin versions via jenkins-ui (http://localhost:9090/pluginManager/) and restart

![Jenkins-UI update plugins](images/update-all-plugins.png)

* Verify the plugin installation
    * Check if jenkins starts up correctly and builds all example pipelines successfully
    * verify installation of all plugins via jenkins-ui (http://localhost:9090/script) executing the following command

![Jenkins-UI plugin list](images/get-plugin-list.png)

```groovy
Jenkins.instance.pluginManager.activePlugins.sort().each {
    println "${it.shortName}:${it.version}"
}
```

* Share and publish your plugin updates
    * Make sure you have updated `plugins.txt` with working versions of the plugins
    * commit and push changes to your feature-branch and submit a pr

Note that `plugins.txt` contains the whole dependency tree, including transitive plugin dependencies.
The bare minimum of plugins that are needed is this:

```shell
docker-workflow # Used in example builds
git # Used in example builds
junit # Used in example builds
pipeline-utility-steps # Used in example builds, by gitops-build-lib
pipeline-stage-view # Only necessary for better visualization of the builds
prometheus # Necessary to fill Jenkins dashboard in Grafana
scm-manager # Used in example builds
workflow-aggregator # Pipelines plugin, used in example builds
```

Note that, when running locally we also need `kubernetes` and `configuration-as-code` but these are contained in [our
jenkins helm image](https://github.com/cloudogu/jenkins-helm-image/blob/5.8.1-1/Dockerfile) (extracted from the
[corresponding helm chart version](https://github.com/jenkinsci/helm-charts/blob/jenkins-5.8.1/charts/jenkins/values.yaml)).

### Updating all plugins

To get a minimal list of plugins, start an empty jenkins that
uses [the base image of our image](https://github.com/cloudogu/jenkins-helm-image/blob/main/Dockerfile):

```shell
docker run --rm -v $RANDOM-tmp-jenkins:/var/jenkins_home  jenkins/jenkins:2.479.2-jdk17
```

We need a volume to persist the plugins when jenkins restarts.  
(These can be cleaned up afterwards like so: `docker volume ls -q | grep jenkins | xargs -I {} docker volume rm {}`).

Then

* manually install the bare minimum of plugins mentioned above
* extract the plugins using the groovy console as mentioned above
* Write the output into `plugins.txt`

We should automate this!

## Local development

* Run locally
    * Run from IDE (allows for easy debugging), works e.g. with IntelliJ IDEA
      Note: If you encounter `error=2, No such file or directory`,
      it might be necessary to explicitly set your `PATH` in Run Configuration's Environment Section.
    * From shell:  
      Run
        ```shell
       ./mvnw package -DskipTests
       ./mvnw exec:java -Dexec.arguments="<gopParamsHere>"
         ```
* Running inside the container:
    * Build and run dev Container:
      ```shell
      docker build -t gitops-playground:dev --build-arg ENV=dev --progress=plain --pull .
      docker run --rm -it -u $(id -u) -v ~/.config/k3d/kubeconfig-gitops-playground.yaml:/home/.kube/config \
        --net=host gitops-playground:dev #params
       ```
    * Hint: You can speed up the process by installing the Jenkins plugins from your filesystem, instead of from the
      internet.  
      To do so, download the plugins into a folder, then set this folder vie env var:  
      `JENKINS_PLUGIN_FOLDER=$(pwd) java -classpath .. # See above`.  
      A working combination of plugins be extracted from the image:
        ```bash
        id=$(docker create --pull=always ghcr.io/cloudogu/gitops-playground:main)
        docker cp $id:/gitops/jenkins-plugins .
        docker rm -v $id
        ```

## Testing OIDC locally

The GOP can be tested with a local Keycloak realm. SCM-Manager is excluded because it currently has no OIDC support in
GOP.

Create or reuse a local k3d cluster, install Keycloak and apply the OIDC-enabled GOP profile:

```bash
make cluster
make keycloak
make image
docker run --rm -t \
  -v ~/.config/k3d/kubeconfig-gitops-playground.yaml:/home/.kube/config \
  --net=host \
  local/gop --profile=keycloak
```

`make keycloak` installs the local Keycloak realm from [`docs/oidc/realm-export.json`](oidc/realm-export.json) and
configures CoreDNS so pods can resolve `keycloak.local.gd`. The `keycloak` profile uses the matching typed OIDC config
from [`src/main/resources/application-keycloak.yaml`](../src/main/resources/application-keycloak.yaml).

Local test users:

| Username | Password | Group        | Expected access                                          |
|:---------|:---------|:-------------|:---------------------------------------------------------|
| `admin`  | `admin`  | `gop-admins` | Full admin access in Argo CD, Jenkins, Grafana and Vault |
| `user`   | `user`   | -            | No GOP admin permissions                                 |

The relevant GOP OIDC config fields are `issuerUrl`, `clientId`, `clientSecret`, `scopes` and `adminGroupName`.
`adminGroupName` is intentionally the only authorization mapping GOP configures. New users must not receive admin
permissions unless the identity provider includes them in that group claim.

Jenkins uses the OIDC security realm and an explicit `escapeHatch` with the configured local Jenkins admin user and
password. Opening Jenkins normally starts the OIDC login flow. Use `http://jenkins.localhost/login` with the configured
local Jenkins admin credentials for the fallback login. The form posts to Jenkins' internal `securityRealm/escapeHatch`
endpoint; that endpoint is not a standalone browser page. If the browser has already started an OIDC login flow and gets
redirected between Jenkins and Keycloak, use a private browser window or clear the Jenkins and Keycloak cookies before
testing the fallback login. This keeps the local fallback login deterministic instead of depending on manually supplied
JCasC snippets.

### External OIDC providers

For external providers, create one client per tool and configure the same fields under:

* `features.argocd.oidc`
* `features.monitoring.oidc`
* `features.secrets.vault.oidc`
* `jenkins.oidc`

The provider must expose a `groups` claim containing the configured `adminGroupName`. Configure redirect URIs for the
tool URLs that GOP exposes, for example:

* Argo CD: `<argocd-url>/auth/callback`
* Jenkins: `<jenkins-url>/securityRealm/finishLogin`
* Grafana: `<grafana-url>/login/generic_oauth`
* Vault: `<vault-url>/ui/vault/auth/oidc/oidc/callback`

## Testing URL separator hyphens

```bash
docker run --rm -t  -u $(id -u) \
    -v ~/.config/k3d/kubeconfig-gitops-playground.yaml:/home/.kube/config \
    -v $(pwd)/gitops-playground.yaml:/config/gitops-playground.yaml \
    --net=host \
   gitops-playground:dev --yes --argocd --base-url=http://localhost  --ingress --monitoring --vault=dev --url-separator-hyphen

# Create localhost entries with hyphens
echo 127.0.0.1 $(kubectl get ingress -A  -o jsonpath='{.items[*].spec.rules[*].host}') | sudo tee -a /etc/hosts

# Produce clickable links:
kubectl get --all-namespaces ingress -o json 2> /dev/null | jq -r '.items[] | .spec.rules[] | .host as $host | .http.paths[] | ( "http://" + $host + .path )' | sort | grep -v ^/
```

## External registry for development

If you need to emulate an "external", private registry with credentials, then install it like so:

```bash
helm repo add harbor https://helm.goharbor.io
helm upgrade -i my-harbor harbor/harbor -f ./scripts/dev/registries/external-registry-values.yaml --version 1.14.2 --namespace harbor --create-namespace
```

Once it's up and running either create your own private project or just set the existing `library` to private:

```bash
curl -X PUT -u admin:Harbor12345 'http://localhost:30002/api/v2.0/projects/1'  -H 'Content-Type: application/json' \
--data-raw '{"metadata":{"public":"false", "id":1,"project_id":1}}'
```

Then either import external images like so (requires `skopeo` but no prior pulling or insecure config necessary):

```bash
skopeo copy docker://alpine/kubectl:1.35.4 --dest-creds admin:Harbor12345 --dest-tls-verify=false  docker://localhost:30002/library/kubectl:1.35.4
```

Alternatively, you could push existing images from your docker daemon.
However, this takes longer (pull first) and you'll have to make sure to add `localhost:30002` to `insecure-registries`
in `/etc/docker/daemon.json` and restart your docker daemon first.

```bash
docker login localhost:30002 -u admin -p Harbor12345
docker tag alpine/kubectl:1.35.4 localhost:30002/library/kubectl:1.35.4
docker push localhost:30002/library/kubectl:1.35.4
```

To make the registry credentials know to kubernetes, apply the following to *each* namespace where they are needed:

```bash
kubectl create secret docker-registry regcred \
--docker-server=localhost:30002 \
--docker-username=admin \
--docker-password=Harbor12345
kubectl patch serviceaccount default -p '{"imagePullSecrets": [{"name": "regcred"}]}'
```

This will work for all pods that don't use their own ServiceAccount.
That is, for most helm charts, you'll need to set an individual value.

## Testing two registries

### Basic test

* Start playground once,
* then again with these parameters:  
  `--registry-url=localhost:30000 --registry-proxy-url=localhost:30000 --registry-proxy-username=Proxy --registry-proxy-password=Proxy12345`
* The petclinic pipelines should still run

### Proper test

**Some hints before getting started**

* Follow these steps in order
* Important: Harbor has to be set up after initializing the cluster, but before installing GOP.  
  Otherwise GOP deploys its own registry, leading to port conflicts:  
  `Service "harbor" is invalid: spec.ports[0].nodePort: Invalid value: 30000: provided port is already allocated`
* By default, `docker run` relies on the `gitops-playground:dev` image.

**Setup**

To set-up harbor with two projects, you can use the target "prepare-two-registries".

```shell
make prepare-two-registries
```

Afer that, deploy GOP with the generated config file:

```bash
# Create a docker container or use an available image from a registry
# docker build -t gop:dev .
GOP_IMAGE=ghcr.io/cloudogu/gitops-playground
PATH_TWO_REGISTRIES=./scripts/local/two-registries.yaml #Adjust to path above

docker run --rm -t -u $(id -u) \
   -v ~/.config/k3d/kubeconfig-gitops-playground.yaml:/home/.kube/config \
   -v ${PATH_TWO_REGISTRIES}:/home/two-registries.yaml \
    --net=host \
    ${GOP_IMAGE} -x \
    --config-file=/home/two-registries.yaml 
    
    # Or with config file --config-file=/config/gitops-playground.yaml
```

## Testing Network Policies locally

For the implemented communication paths, blocked examples and configuration boundaries,
see [NetworkPolicy communication model](NetworkPolicies.md).

Use the `full-netpols` profile to test the GOP NetworkPolicies end-to-end on a local k3d cluster. The profile
deliberately keeps environment-specific CIDRs empty:

```yaml
application:
    netpols: true
    networkPolicies:
        bootstrapCidrs: [ ]
        registryAccessCidrs: [ ]
        egressIsolation: false
        externalConnections: [ ]
```

Environment-specific CIDRs and external connections must be supplied through an additional local config file. Do not add
host-specific CIDRs or external endpoints to `application-full-netpols.yaml`.

Create a fresh local cluster first:

```bash
./scripts/init-cluster.sh --cluster-name=gitops-playground
```

Determine the Docker gateway used by the k3d server container:

```bash
docker inspect k3d-gitops-playground-server-0 \
  --format '{{range $name, $net := .NetworkSettings.Networks}}{{printf "%s gateway=%s ip=%s\n" $name $net.Gateway $net.IPAddress}}{{end}}'
```

Example output:

```text
k3d-gitops-playground gateway=172.18.0.1 ip=172.18.0.2
```

Copy the example config and replace `<K3D_GATEWAY>` with the gateway from the previous command:

```bash
cp scripts/dev/network-policies/netpol-local.example.yaml scripts/dev/network-policies/netpol-local.yaml
```

For the example above, the resulting local config is:

```yaml
application:
    networkPolicies:
        bootstrapCidrs:
            - 172.18.0.1/32
        registryAccessCidrs:
            - 0.0.0.0/0
        egressIsolation: false
        externalConnections: [ ]
```

`bootstrapCidrs` allows a GOP process running outside Kubernetes to reach internal services such as SCM-Manager and
Jenkins during bootstrap and subsequent GOP runs. Keep this CIDR as restrictive as possible.

`registryAccessCidrs: 0.0.0.0/0` is only intended for the ephemeral local k3d integration-test environment. The Jenkins
agents use the host Docker socket and k3d/Docker NAT can rewrite the source address of registry pushes. Do not use this
value as a production default.

`externalConnections` contains environment-specific CIDR/port allowances for external systems. The current
implementation supports external egress from the Argo CD repo server. The committed `full-netpols` profile therefore
keeps this list empty; put concrete CIDRs only into a local or environment-specific override such as
`netpol-local.yaml`.

`egressIsolation` is deliberately `false` by default. A configured external connection does not restrict traffic while
egress isolation is disabled.

Setting `egressIsolation` to `true` isolates all egress traffic of the Argo CD repo server. In this mode, every external
destination required by the repo server must be configured explicitly, including external SCM systems as well as Git and
Helm repositories. Otherwise Argo CD applications depending on non-configured external repositories will fail to
refresh. For an external SCM-Manager test, use for example:

```yaml
application:
    networkPolicies:
        egressIsolation: true
        externalConnections:
            -   name: external-scm-manager
                tool: argocd-repo-server
                direction: egress
                cidrs:
                    - <EXTERNAL_SCM_CIDR>
                ports:
                    -   protocol: TCP
                        port: 443
```

The example above only demonstrates the SCM connection. In a real deployment, all other external Git and Helm repository
destinations required by the Argo CD repo server must also be configured before enabling egress isolation.

Standard Kubernetes NetworkPolicies use CIDRs, not host names. Only use egress isolation when all required destination
CIDRs are known and sufficiently stable.

When NetworkPolicies are enabled, Vault uses the chart-provided NetworkPolicy with a GOP-defined least-privilege ingress
configuration. Vault-to-Vault traffic is allowed on ports 8200/8201, External Secrets can reach the Vault API on port
8200, and the GOP-managed Traefik ingress can reach port 8200 when a Vault ingress is configured. Application namespaces
do not receive direct Vault network access by default; applications should consume Vault-backed values through External
Secrets.

The GOP profiles currently use Vault development mode. Vault dev mode is intended for development/testing and stores
data in memory, so it must not be used as persistent customer secret storage. Direct application access to Vault should
only be introduced together with a production-ready Vault setup and explicit per-namespace/service-account
authorization.

Start GOP with both the normal credentials config and the local NetworkPolicy override:

```bash
./mvnw exec:java \
  -Dexec.arguments="--yes --profile=full-netpols -x --config-file=credentials.yaml --config-file=scripts/dev/network-policies/netpol-local.yaml"
```

The same arguments can be used in an IDE run configuration:

```text
--yes
--profile=full-netpols
-x
--config-file=credentials.yaml
--config-file=scripts/dev/network-policies/netpol-local.yaml
```

### Run GOP from the Docker image

To verify the actual GOP image with NetworkPolicies, build the image locally:

```bash
docker build -t gitops-playground:dev --build-arg ENV=dev --progress=plain --pull .
```

Run the image with host networking, mount the k3d kubeconfig and the local NetworkPolicy override, and use the
`full-netpols` profile. This example intentionally does not mount an additional credentials file:

```bash
docker run --rm -it \
  --network=host \
  -e KUBECONFIG=/home/.kube/config \
  -v "$HOME/.config/k3d/kubeconfig-gitops-playground.yaml:/home/.kube/config:ro" \
  -v "$(pwd)/scripts/dev/network-policies/netpol-local.yaml:/home/netpol-local.yaml:ro" \
  gitops-playground:dev \
  --yes \
  --profile=full-netpols \
  -x \
  --config-file=/home/netpol-local.yaml
```

`--network=host` is required for this local k3d setup so that the GOP container can reach services exposed by the
cluster. The local `netpol-local.yaml` is an environment-specific test workaround and is intentionally not committed.
Use `scripts/dev/network-policies/netpol-local.example.yaml` as the template and adjust `bootstrapCidrs` to the gateway
of the local k3d Docker network.

After the rollout, verify that the required policies exist:

```bash
kubectl get networkpolicy -A

kubectl -n scm-manager get networkpolicy allow-required-access-to-scm-manager -o yaml
kubectl -n jenkins get networkpolicy allow-required-access-to-jenkins -o yaml
kubectl -n registry get networkpolicy allow-required-access-to-registry -o yaml
```

Then run the `full-netpols` integration tests:

```bash
./mvnw failsafe:integration-test failsafe:verify \
  -Dmicronaut.environments=full-netpols \
  -Dsurefire.reportNameSuffix=full-netpols
```

The integration test covers the complete local communication path, including Jenkins controller and agent access to
SCM-Manager, agent access to the Jenkins controller, Docker push to the internal registry, and the example application
deployment.

The local override file `scripts/dev/network-policies/netpol-local.yaml` is intentionally ignored by Git because its
`bootstrapCidrs` value depends on the local Docker/k3d network. Only the example file should be committed.

The Jenkins CI test uses its own generated test-only override. It intentionally uses broad CIDRs in the ephemeral k3d
cluster because the CI runner uses host networking and the source addresses depend on the runner network setup. These CI
values must not be copied into production configuration.

## Emulate an airgapped environment

Let's set up our local playground to emulate an airgapped env, as some of our customers have.

Note that with approach bellow, the whole k3d cluster is airgapped with one exception: the Jenkins agents can work
around this.
To be able to run the `docker` plugin in Jenkins (in a k3d cluster that only provides containerd) we mount the host's
docker socket into the agents.
From there it can start containers which are not airgapped.
So this approach is not suitable to test if the builds use any public images.
One solution could be to apply the `iptables` rule mentioned bellow to `docker0` (not tested).

The approach discussed here is suitable to check if the cluster tries to load anything from the internet,
like images or helm charts.

### Setup cluster

You can prepare the airgapped cluster, by calling make with the "prepare-airgappe-cluster" target:

```bash
make prepare-airgapped-cluster
```

This will setup a local image registry and upload all necessary images into it, while simultaneously binding it to the
newly creates k3d-cluster "airgapped-playground".

### Install the playground

Don't disconnect from the internet yet, because

* k3d needs some images itself, e.g. the `local-path-provisioner` (see Troubleshooting) which are only pulled on demand.
  In this case when the first PVC gets provisioned.
* SCMM needs to download the plugins from the internet
* Helm repo updates need access to the internet
* Argo CD images are not configurable yet and may still be pulled on demand.
* Jenkins and SCM-Manager images can be pointed at the prepared registry via `jenkins.jenkinsImage` and
  `scm.scmManager.scmmImage`; see `scripts/dev/airgapped/gop_airgapped_config.yaml`.

So, start the installation and once Argo CD is running, go offline.

```bash
docker run -it -u $(id -u) \
    -v ~/.config/k3d/kubeconfig-airgapped-playground.yaml:/home/.kube/config \
    -v ./scripts/dev/airgapped/gop_airgapped_config.yaml:/gop.yaml \
    --net=host gitops-playground:latest --config-file=/gop.yaml -x 
```

## Notifications / E-Mail

Notifications are implemented via Mail.  
To test with an external mail server, set up the configuration as follows:

```
--argocd --monitoring \
--smtp-address <smtp.server.address> --smtp-port <port> --smtp-user <login-username> --smtp-password 'your-secret' \
--grafana-email-to recipient@example.com --argocd-email-to-user recipient@example.com --argocd-email-to-admin recipient@example.com --argocd-email-from sender@example.com --grafana-email-from sender@example.com 
```

For testing, an email can be sent via the Grafana UI.  
Go to Alerting > Notifications, here at contact Points click on the right side at provisioned email contact on "View
contact point"   
Here you can check if the configuration is implemented correctly and fire up a Testmail.

For testing Argo CD, just uncomment some of the defaultTriggers in it's values.yaml and it will send a lot of emails.

## Troubleshooting

When stuck in `Pending` this might be due to volumes not being provisioned

```bash
k get pod -n kube-system
NAME                                                         READY   STATUS             RESTARTS      AGE
helper-pod-create-pvc-a3d2db89-5662-43c7-a945-22db6f52916d   0/1     ImagePullBackOff   0             72s
```

### Using ingresses locally

For testing (or because it's more convenient than remembering node ports) ingresses can be used.
For that, k3d provides its own ingress controller traefik.

```bash
docker run --rm -it -u $(id -u) \
  -v ~/.config/k3d/kubeconfig-gitops-playground.yaml:/home/.kube/config \
  --net=host \
  gitops-playground:dev --argocd --monitoring --vault=dev -x --yes \
  --argocd-url argocd.localhost --grafana-url grafana.localhost --vault-url vault.localhost \
  --mail-url mail.localhost --petclinic-base-domain petclinic.localhost \
```

Once Jenkins and Argo CD are through with their initial steps you can conveniently get all ingresses via

```shell
$ kubectl get ingress -A
NAMESPACE                 NAME                            CLASS     HOSTS                                                          ADDRESS                                                PORTS   AGE
argocd                    argocd-server                   traefik   argocd.localhost                                 192.168.178.42,2001:e1:1234:1234:1234:1234:1234:1234   80      14m
# ...
```

Where opening for example http://argocd.localhost in your browser should work.

The `base-domain` parameters lead to URLs in the following schema:  
`<stage>.<app-name>.<parameter>`, e.g.

## Version info

`gop --version` prints the Git tags (if present), the abbreviated commit hash and the build timestamp, followed by
copyright and license information.

The `git-commit-id-maven-plugin` provides the Git tags and the abbreviated commit hash during the Maven build.
Maven provides the build timestamp (`maven.build.timestamp`), while `pom.xml` defines the copyright and license information.
Maven resource filtering resolves the `versionName` property from `pom.xml` in `src/main/version/version-name.txt`
and packages the generated resource with the application.
New commits therefore don't change an already built image: it keeps reporting the commit it was built from.

## Generate schema.json

Run `GenerateJsonSchema.java` from your IDE.

Or build the application and run the generator directly:

````shell
./mvnw package -DskipTests
java -classpath target/gitops-playground-cli-0.1.jar com.cloudogu.gitops.cli.GenerateJsonSchema
````

Or build and run it via Docker while mounting the local `docs` directory:

```shell
docker build -t gitops-playground:dev --build-arg ENV=dev --progress=plain .
docker run --rm \
  -v "$PWD/docs:/work/docs" \
  -w /work \
  --entrypoint java \
  gitops-playground:dev \
  -classpath /app/gitops-playground.jar \
  com.cloudogu.gitops.cli.GenerateJsonSchema
```

## Releasing

### Release

> [!IMPORTANT]
> Only run one release build at a time, across all branches. Before you start, check in Jenkins that no other build
> with `performRelease` is running. Concurrent release builds can end up with the same version: the second build
> deletes the first one's draft release and overwrites its image tag before the tag push fails.

Preferred on `main` branch:

- Open
  Jenkins https://ecosystem.cloudogu.com/jenkins/job/cloudogu-github/job/gitops-playground/job/main/build?delay=0sec
- Build with Parameters:
    - Check performRelease
    - In the edit box releaseVersion is the current release version. It's guessed on earlier created Tags. Increment
      Minor or Patch to the release version what you want to created e.g. 0.100.X -> 0.101.X or vice versa 0.X.100 ->
      0.X.101). Hint: Be sure to follow the Semver Version 1 Standard!
    - Optional: set helmChartVersion to the gop-helm chart version for this release, e.g. for a minor or major chart
      bump. Leave it empty to increment the chart's patch version. See
      [Updating the GOP Helm chart](#updating-the-gop-helm-chart).
    - Hit the green Build button
- If you are absolutely certain that the integration tests won't fail, you can check the skipIntegrationTests box.

On `non main` Branch:

- Open Jenkins https://ecosystem.cloudogu.com/jenkins/job/cloudogu-github/job/gitops-playground/ and select the non-
  `main`
  branch you want to release, then open `Build with Parameters`.
- Build with Parameters:
    - Check performRelease
    - In the edit box releaseVersion is the current release version. It's guessed on earlier created Tags. Increment
      Minor or Patch to the release version what you want to created e.g. 0.100.X -> 0.101.X or vice versa 0.X.100 ->
      0.X.101). Hint: Be sure to follow the Semver Version 1 Standard!
    - Optional: set helmChartVersion to the gop-helm chart version for this release, e.g. for a minor or major chart
      bump. Leave it empty to increment the chart's patch version. See
      [Updating the GOP Helm chart](#updating-the-gop-helm-chart).
    - Hit the green Build button
- If you are absolutely certain that the integration tests won't fail, you can check the skipIntegrationTests box.
- Because the release does not run on `main`, the build pauses in the `Resolve tag` stage. Hover over the `Resolve tag`
  stage in the stage view and click `Release from non-main branch` within 5 minutes, otherwise the build is aborted.

![Confirm a release from a non-main branch in the Jenkins stage view](images/jenkins-confirm-release.svg)

Continue with Releasing with [Updating the GOP Helm chart](#updating-the-gop-helm-chart)

### Releasing old (Deprecated)

On `main` branch:

````shell
TAG=0.5.0

git checkout main \
&& git pull \
&& git tag -s $TAG -m $TAG \
&& git push --follow-tags \
&& xdg-open https://ecosystem.cloudogu.com/jenkins/job/cloudogu-github/job/gitops-playground/job/main/build?delay=0sec
````

For now, please start a Jenkins Build of `main` manually.  
We might introduce tag builds in our Jenkins organization at a later stage.

A GitHub release containing all merged PRs since the last release is created automatically via
a [GitHub action](../.github/workflows/create-release.yml).~~

### Updating the GOP Helm chart

After the GOP image for `$TAG` has been published, update the
[GOP Helm chart](https://github.com/cloudogu/gop-helm) before considering the release complete. This keeps the chart,
its configuration documentation, and the GOP image on compatible versions and prevents installations from silently
using `latest`.

#### Automated (default)

A release build prepares the chart update in the `Update Helm Chart` stage, which only runs when `performRelease` is
checked:

- It sets `appVersion` in `Chart.yaml`, `image.tag` in `values.yaml`, the version-specific links and `GOP_VERSION` in
  `README.md`, and the expected image versions in `tests/job_test.yaml` to `$TAG`.
- It sets the chart `version` in `Chart.yaml` and `CHART_VERSION` in `README.md` to the `helmChartVersion` build
  parameter. If the parameter is empty, it increments the current chart version by one patch level.
- Because `main` of `gop-helm` is protected, it opens the pull request `feature/update-gop-$TAG` instead of pushing.
- It emails the pull request link to the developer who started the release and adds it to the build description.

What you still have to do:

1. Review the pull request. If the chart needs a minor or major version bump and you did not set `helmChartVersion`,
   adjust `version` in `Chart.yaml` and `CHART_VERSION` in `README.md` on the pull request branch.
2. Merge the pull request once the `gop-helm` CI is green.
3. Tag and publish the new chart version as described in the
   [`gop-helm` release documentation](https://github.com/cloudogu/gop-helm#releasing).
4. Verify that rendering the released chart without an `image.tag` override uses `$TAG` and never `latest`.

#### Manual (fallback)

Use these steps if the `Update Helm Chart` stage failed (the release build is then marked `UNSTABLE`) or no pull request
was created.

1. Create a branch in the `gop-helm` repository.
2. Set `image.tag` in `values.yaml` and `appVersion` in `Chart.yaml` to `$TAG`.
3. Increment the chart `version` in `Chart.yaml` according to semantic versioning.
4. Update the version-specific GOP configuration and schema links in `README.md` and `values.yaml`.
5. Update the expected default and fallback image versions in `tests/job_test.yaml`.
6. Validate the chart from the `gop-helm` repository:

    ````shell
    if ! helm plugin list | grep -q '^unittest'; then
      helm plugin install https://github.com/helm-unittest/helm-unittest
    fi

    helm lint .
    helm unittest .
    ````

7. Create and merge the `gop-helm` pull request.
8. Tag and publish the new chart version as described in the
   [`gop-helm` release documentation](https://github.com/cloudogu/gop-helm#releasing).
9. Verify that rendering the released chart without an `image.tag` override uses `$TAG` and never `latest`.

## Installing ArgoCD Operator

This guide provides instructions for developers to install the ArgoCD Operator locally.

### Prerequisites:

Ensure you have the following installed on your system:

- Git: For cloning the repository.
- golang: Version >= 1.24

### Installation Script

Copy the following script, paste it into your Terminal and execute it.

```shell
git clone https://github.com/argoproj-labs/argocd-operator && \
cd argocd-operator && \
git checkout release-0.16 && \
make deploy IMG=quay.io/argoprojlabs/argocd-operator:v0.15.0
```

### Install ingress manually

The ArgoCD installed via Operator is namespace isolated and therefor can not deploy an ingress-controller, because of
global scoped configurations.
GOP has to be startet with ``` --insecure ``` because of we do not use https locally.
We have to install the ingress-controller manually:

```shell
helm upgrade --install traefik traefik/traefik --version 4.12.1 --namespace traefik --create-namespace 
```

If the helm repos are not present or up-to-date:

```shell
helm repo add traefik https://traefik.github.io/charts
helm repo update
helm install traefik traefik/traefik --version 41.7.1
```