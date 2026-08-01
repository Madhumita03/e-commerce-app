# .github/branch-protection.md
# ============================================================
# Branch Protection Configuration Guide
# ============================================================
# Apply these settings in:
#   GitHub → Repository → Settings → Branches → Branch protection rules
#
# Branch: main
# ============================================================

## Required Status Checks (block merge until these pass)

### Core CI (ci.yml)
- `Build & Test (Java 21)`
- `SonarQube – SAST & Quality Gate`
- `Trivy – Filesystem Scan (deps + secrets)`
- `Docker Build + Trivy Container Scan – api-gateway`
- `Docker Build + Trivy Container Scan – product-service`
- `Docker Build + Trivy Container Scan – order-service`
- `Docker Build + Trivy Container Scan – payment-service`
- `Quality Gate – All Checks`

### Dependency Review (dependency-review.yml)
- `Dependency Review (CVE diff)`

### Fortify (ci.yml – inline job)
- `Fortify – SAST Scan`

## Other Required Settings
- ✅ Require pull request reviews before merging (min: 1 reviewer)
- ✅ Dismiss stale pull request approvals when new commits are pushed
- ✅ Require review from Code Owners (CODEOWNERS file)
- ✅ Require status checks to pass before merging
- ✅ Require branches to be up to date before merging
- ✅ Require signed commits
- ✅ Include administrators (even admins can't bypass)
- ✅ Restrict pushes that create matching branches
- ✅ Do not allow force pushes
- ✅ Do not allow deletions

## Branch: develop
Same as main but:
- Required reviewers: 1 (instead of 2 for main)
- Allow squash merging and rebase merging
