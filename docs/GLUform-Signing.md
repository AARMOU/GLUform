# One permanent GLUform app

Android updates an app in place only when the new APK has the same signing key and app ID, and a version number that is not lower. Earlier test builds used a new random key each time, so each one needed a separate install.

| Build | App on the phone | Updates in place |
| --- | --- | --- |
| Signing secrets present | **GLUform Dev**, `com.gluform.app.dev` | Yes, designs and settings stay |
| No signing secrets | **GLUform Temporary**, `com.gluform.app.dev.temporary` | No, uninstall the previous temporary build first |

## Set up once

1. On your Windows PC run `scripts/make-signing-key.ps1` with `powershell -ExecutionPolicy Bypass -File make-signing-key.ps1`. It writes a `GLUform-signing-key` folder to Documents and uploads nothing.
2. On GitHub open **Settings → Secrets and variables → Actions → New repository secret**. Add `GLUFORM_KEYSTORE_BASE64` from file 1 and `GLUFORM_KEYSTORE_PASSWORD` from file 2.
3. Back up the folder privately. GitHub cannot show a saved secret again. If the key is lost, installed copies can never be updated.
4. Run the workflow again. Its summary shows the certificate's SHA-256. Optionally save that as a repository **variable** named `GLUFORM_CERT_SHA256`. Later builds then fail if the key ever changes.

The key belongs only in those secrets and your backup. Never commit it or paste it into an issue or chat. Anyone who can push a workflow to this repository can use its secrets, so review who has write access. GitHub does not give secrets to pull requests from forks.

Moving from Agent 4 is one last manual step. Save each design as `.sc`, open the copies in GLUform Dev and enter the model settings again.
