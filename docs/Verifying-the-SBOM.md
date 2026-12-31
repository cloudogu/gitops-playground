# Verifying the SBOM

Each GitHub release includes a CycloneDX SBOM (`*.sbom.cdx.json`) and a detached GPG signature (`*.sbom.cdx.json.asc`).
The signature is created with the key of our bot account ces-marvin (key UID: `Renovate Bot <cesmarvin@cloudogu.com>`).

|                         |                                                                                |
|-------------------------|--------------------------------------------------------------------------------|
| Primary key fingerprint | `8605 0FEF A0D7 B166 541F 5B35 503C 1B6C 9673 D8BF`                            |
| Keyserver               | [keys.openpgp.org](https://keys.openpgp.org/search?q=cesmarvin%40cloudogu.com) |

```bash
gpg --keyserver hkps://keys.openpgp.org --recv-keys 86050FEFA0D7B166541F5B35503C1B6C9673D8BF
gpg --verify gitops-playground-<version>.sbom.cdx.json.asc gitops-playground-<version>.sbom.cdx.json
```

`gpg --verify` must report `Good signature`, and the fingerprint must match the one above.
The warning `This key is not certified with a trusted signature` is expected unless you have certified the key locally.
