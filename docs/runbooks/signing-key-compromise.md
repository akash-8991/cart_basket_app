# Signing-key compromise

The app's **upload key** (CI secrets `SMARTCART_KEYSTORE_*`, D-039) may have been exposed. With Play App Signing, Google holds the app signing key that users' phones trust; the upload key only proves a release came from the team, and Google can reset it.

1. Remove the CI secrets (GitHub → Settings → Secrets) so no further release is signed with it, and disable the signed-release job if needed.
2. Ask Google Play Console support to reset the upload key; generate a new one on a trusted machine (`docs/phase5/PLAN.md`, notes from 5.2) and register it as instructed.
3. Check the Play Console for releases you didn't make. An unexpected release: halt its rollout at once.
4. Add the new key's secrets to CI. Update App Links (`SMARTCART_APP_LINKS`) only if the app signing certificate itself changed (it doesn't with an upload-key reset).
5. If the app signing key itself is exposed (only possible without Play App Signing), it can't be rotated in place: this needs Google's key-upgrade process and a security review.
