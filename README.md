# GitOps Playground

The GitOps Playground (GOP) creates a complete GitOps-based operational stack for an internal developer platform with a
single command: on your machine, in your datacenter or in the cloud, even in air-gapped environments.
It sets up Argo CD with a ready-to-use repository structure, Git hosting, CI pipelines, monitoring, secrets management
and ingress, and can push your own content to Git during installation.

## Getting Started

Try GOP on a local cluster with a single command, see [TL;DR](docs/Overview.md#tldr).
For an overview of features and profiles, see [Overview](docs/Overview.md).
For all installation options, see [Installation](docs/Installation.md).

## Help

If you need assistance please take a look at [docs.cloudogu.com](https://docs.cloudogu.com/).
The sources of the documentation are in the [docs](docs) folder of this repository.

## Examples

* [GitOps patterns](https://github.com/cloudogu/gitops-patterns): our recommended practices for structuring GitOps
  repositories
* [GitOps examples](https://github.com/cloudogu/gitops-examples): example repositories and applications
* [gitops-build-lib](https://github.com/cloudogu/gitops-build-lib): Jenkins pipelines for GitOps deployments
* [Example applications](docs/Applications.md#example-applications) deployed by GOP

[![GOP features](docs/images/gitops-playground-features.drawio.svg)](https://cdn.jsdelivr.net/gh/cloudogu/gitops-playground@main/docs/images/gitops-playground-features.drawio.svg "View full size")

For local and a production setup, see [Installation](docs/Installation.md#overview).

## SBOM

Each GitHub release includes a CycloneDX SBOM and a detached GPG signature.
To check that an SBOM is authentic, see [Verifying the SBOM](docs/Verifying-the-SBOM.md).

## Feature Requests

Are you missing a feature or do you have an idea for the GOP?
Please contact us at [PLACEHOLDER] or open an issue on [GitHub Issues](https://github.com/cloudogu/gitops-playground/issues).

## License

Copyright © 2020 - present Cloudogu GmbH
Licensed under AGPL-3, see [LICENSE](LICENSE) for details.

You should have received a copy of the GNU Affero General Public License along with this program. If not,
see https://www.gnu.org/licenses/.

GitOps Playground© for use with Argo™, Git™, Jenkins®, Kubernetes®, Helm®, Grafana®, Prometheus®, Vault®, Docker®, GitLab®,
OpenShift® and SCM-Manager

Argo™ is an unregistered trademark of The Linux Foundation®  
Git™ is an unregistered trademark of Software Freedom Conservancy Inc.  
Jenkins® is a registered trademark of LF Charities Inc.  
Kubernetes® and the Kubernetes logo® are registered trademarks of The Linux Foundation®  
K8s® is a registered trademark of The Linux Foundation®  
The Grafana Labs Marks are trademarks of Grafana Labs, and are used with Grafana Labs’ permission. We are not affiliated
with, endorsed or sponsored by Grafana Labs or its affiliates.  
Prometheus® is a registered trademark of The Linux Foundation®  
Vault® and the Vault logo® are registered trademarks of HashiCorp® (http://www.hashicorp.com/)  
Helm® is a registered trademark of The Linux Foundation®  
Docker® is a registered trademark of Docker, Inc.  
GitLab® is a registered trademark of GitLab, Inc.  
GitHub® is a registered trademark of GitHub, Inc.  
Red Hat® and OpenShift® are registered trademarks of Red Hat, Inc. in the United States and other countries.  
Java® is a registered trademark of Oracle and/or its affiliates.  
Linux® is the registered trademark of Linus Torvalds in the U.S. and other countries.  
Windows® is a registered trademark of Microsoft Corporation. Mac® and macOS® are trademarks of Apple Inc.

## Written Offer

Written Offer for Source Code:

Information on the license conditions and - if required by the license - on the source code is available free of charge
on request.  
However, some licenses require providing physical copies of the source or object code. If this is the case, you can
request a copy of the source code. A small fee is charged for these services to cover the cost of physical distribution.

To receive a copy of the source code, you can either submit a written request to

Cloudogu GmbH  
Garküche 1  
38100 Braunschweig

or you may email hello@cloudogu.com.

Your request must be sent within three years from the date you received the software from Cloudogu that is the subject
of your request or, in the case of source code licensed under the AGPL/GPL/LGPL v3, for as long as Cloudogu offers spare
parts or customer support
for the product, including the components or binaries that are the subject of your request.