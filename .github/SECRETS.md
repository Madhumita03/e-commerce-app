# .github/SECRETS.md
# ============================================================
# Required GitHub Actions Secrets
# ============================================================
# Configure at: Repository → Settings → Secrets and variables → Actions
#
# For organization-wide secrets (shared across repos):
#   Organization → Settings → Secrets and variables → Actions
# ============================================================

## 🔑 Required Secrets

### SonarQube / SonarCloud
| Secret | Description | How to obtain |
|--------|-------------|---------------|
| `SONAR_TOKEN` | SonarQube user token | SonarCloud: Account → Security → Generate Token |
| `SONAR_HOST_URL` | SonarQube server URL | e.g. `https://sonarcloud.io` or `https://sonar.yourcompany.com` |
| `SONAR_ORGANIZATION` | SonarCloud org key | SonarCloud: Organization → Administration → Key (SonarCloud only; omit for self-hosted) |

**SonarCloud setup:**
```bash
# 1. Create account at https://sonarcloud.io
# 2. Import GitHub organization
# 3. Generate token: Account → Security → Generate Tokens
# 4. Create project with key: shopease-ecommerce-platform
```

**Self-hosted SonarQube setup:**
```bash
# docker run -d --name sonarqube -p 9000:9000 sonarqube:community
# Login: admin/admin → change password
# Create project → get token
```

---

### Fortify
| Secret | Description | How to obtain |
|--------|-------------|---------------|
| `FORTIFY_TENANT` | Fortify on Demand tenant name | FoD Admin Portal → Tenant Settings |
| `FORTIFY_USER` | FoD service account username | FoD Admin → Users → Create Service Account |
| `FORTIFY_TOKEN` | FoD API token (service account password) | FoD Admin → Users → service account → API Token |
| `FORTIFY_MODE` | `fod` or `sca` | Set to `fod` for cloud, `sca` for self-hosted |

**For Fortify SCA (self-hosted) additionally:**
| Secret | Description |
|--------|-------------|
| `FORTIFY_LICENSE` | fortify.license file content (base64: `base64 -w0 fortify.license`) |
| `FORTIFY_SSC_URL` | Software Security Center URL (e.g. `https://ssc.yourcompany.com`) |
| `FORTIFY_SSC_TOKEN` | SSC authentication token |

---

### Container Registry
| Secret | Description | How to obtain |
|--------|-------------|---------------|
| `GHCR_TOKEN` | GitHub Container Registry PAT | GitHub → Settings → Developer settings → Personal access tokens → Classic → `write:packages` scope |

> **Note:** `GITHUB_TOKEN` (automatic) is used for `ghcr.io` push in most cases.
> `GHCR_TOKEN` is only needed for cross-repo image pulls.

---

### Splunk (log shipping – deployment secret, not used by CI workflows)
| Secret | Description | How to obtain |
|--------|-------------|---------------|
| `SPLUNK_HEC_URL` | Splunk HTTP Event Collector base URL | Splunk Cloud: Settings → Data Inputs → HTTP Event Collector; self-hosted: `https://<host>:8088` |
| `SPLUNK_HEC_TOKEN` | HEC token | Splunk: Settings → Data Inputs → HTTP Event Collector → New Token |
| `SPLUNK_ADMIN_PASSWORD` | Local/dev Splunk admin password (docker-compose only) | Set your own; only used by the `splunk` container in `docker-compose.yml` |

These are consumed at **runtime** (each service's `prod` Spring profile via `logging.splunk.url`/`logging.splunk.token`,
and the OTel Collector's `splunk_hec/logs` exporter) — set them as deployment/environment secrets (e.g. in your
`.env` file, Kubernetes Secret, or deployment platform), not as GitHub Actions repo secrets, unless a workflow in
this repo starts pushing telemetry during CI runs.

---

### Notifications (optional)
| Secret | Description |
|--------|-------------|
| `SLACK_WEBHOOK_URL` | Slack Incoming Webhook URL for failure notifications |

---

## 🔧 Setting Secrets via GitHub CLI

```bash
# Install: https://cli.github.com/

gh secret set SONAR_TOKEN        --body "your-sonar-token"
gh secret set SONAR_HOST_URL     --body "https://sonarcloud.io"
gh secret set SONAR_ORGANIZATION --body "your-org-key"

gh secret set FORTIFY_TENANT     --body "your-tenant"
gh secret set FORTIFY_USER       --body "svc-fortify@yourcompany.com"
gh secret set FORTIFY_TOKEN      --body "your-fod-api-token"
gh secret set FORTIFY_MODE       --body "fod"

gh secret set SLACK_WEBHOOK_URL  --body "https://hooks.slack.com/..."
```

---

## 🔒 Security Notes

- **Never** commit secrets to source code
- Service account tokens should have **minimum required permissions** only
- Rotate all tokens every **90 days** (align with SonarQube / Fortify expiry policies)
- Use **organization-level secrets** for tokens shared across repos
- Fortify and SonarQube tokens should be **dedicated service accounts**, not personal tokens
- All secrets are encrypted at rest by GitHub and injected only into authorized workflows
