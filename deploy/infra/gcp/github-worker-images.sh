#!/usr/bin/env bash
# Lets the worker-image and worker-base workflows push to a public-read GCP Artifact Registry Docker repository without
# stored keys: a Workload Identity Federation OIDC provider locked to this repository's main branch, impersonating a
# service account whose only permission is writing to the worker repository.
# Idempotent; prints GCP_WORKER_IMAGE_WIF_PROVIDER and GCP_WORKER_IMAGE_SA for GitHub repository variables.
# Usage: PROJECT=<gcp-project-id> deploy/infra/gcp/github-worker-images.sh
set -euo pipefail
: "${PROJECT:?GCP project ID required}"
REPO_SLUG=${REPO_SLUG:-Eignex/eignex-lab}
REGION=${REGION:-europe-north1}
ARTIFACT_REPO=${ARTIFACT_REPO:-workers}
POOL=${POOL:-github-actions}
PROVIDER=${PROVIDER:-eignex-lab-main}
SA_NAME=${SA_NAME:-lab-worker-image-publisher}
SA_EMAIL="${SA_NAME}@${PROJECT}.iam.gserviceaccount.com"
# GitHub's subject claim prefix for this repository: "repo:<owner>/<repo>" by default, or the immutable
# "repo:<owner>@<id>/<repo>@<id>" form when the repository uses immutable subjects.
SUB_PREFIX=${SUB_PREFIX:-$(gh api "repos/${REPO_SLUG}/actions/oidc/customization/sub" -q '.sub_claim_prefix // empty' 2>/dev/null || true)}
SUB_PREFIX=${SUB_PREFIX:-repo:${REPO_SLUG}}

project_number=$(gcloud projects describe "$PROJECT" --format='value(projectNumber)')

gcloud artifacts repositories describe "$ARTIFACT_REPO" --project="$PROJECT" --location="$REGION" > /dev/null 2>&1 ||
  gcloud artifacts repositories create "$ARTIFACT_REPO" --project="$PROJECT" --location="$REGION" \
    --repository-format=docker --description="Immutable Nomad worker OCI images for ${REPO_SLUG}" --quiet

gcloud artifacts repositories add-iam-policy-binding "$ARTIFACT_REPO" --project="$PROJECT" --location="$REGION" \
  --member=allUsers --role=roles/artifactregistry.reader --quiet > /dev/null

gcloud iam service-accounts describe "$SA_EMAIL" --project="$PROJECT" > /dev/null 2>&1 ||
  gcloud iam service-accounts create "$SA_NAME" --project="$PROJECT" \
    --display-name="GitHub Actions ${REPO_SLUG} worker image publisher" --quiet

gcloud artifacts repositories add-iam-policy-binding "$ARTIFACT_REPO" --project="$PROJECT" --location="$REGION" \
  --member="serviceAccount:${SA_EMAIL}" --role=roles/artifactregistry.writer --quiet > /dev/null

gcloud iam workload-identity-pools describe "$POOL" --project="$PROJECT" --location=global > /dev/null 2>&1 ||
  gcloud iam workload-identity-pools create "$POOL" --project="$PROJECT" --location=global \
    --display-name="GitHub Actions" --quiet

gcloud iam workload-identity-pools providers describe "$PROVIDER" --project="$PROJECT" --location=global \
  --workload-identity-pool="$POOL" > /dev/null 2>&1 ||
  gcloud iam workload-identity-pools providers create-oidc "$PROVIDER" --project="$PROJECT" --location=global \
    --workload-identity-pool="$POOL" --display-name="${REPO_SLUG} main" \
    --issuer-uri="https://token.actions.githubusercontent.com" \
    --attribute-mapping="google.subject=assertion.sub,attribute.repository=assertion.repository,attribute.ref=assertion.ref" \
    --attribute-condition="assertion.repository == '${REPO_SLUG}' && assertion.ref == 'refs/heads/main'" --quiet

gcloud iam service-accounts add-iam-policy-binding "$SA_EMAIL" --project="$PROJECT" \
  --role=roles/iam.workloadIdentityUser \
  --member="principal://iam.googleapis.com/projects/${project_number}/locations/global/workloadIdentityPools/${POOL}/subject/${SUB_PREFIX}:ref:refs/heads/main" \
  --quiet > /dev/null

echo "GCP_WORKER_IMAGE_WIF_PROVIDER=projects/${project_number}/locations/global/workloadIdentityPools/${POOL}/providers/${PROVIDER}"
echo "GCP_WORKER_IMAGE_SA=${SA_EMAIL}"
