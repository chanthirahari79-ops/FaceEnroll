# FaceEnroll (Android)
Kotlin + Compose + CameraX client for the enrollment architecture. Open in Android Studio (Koala+), sync, run (minSdk 26).

## Pairing QR (server shows this)
`{"u":"https://192.168.1.10:8443","t":"<one-time token>","p":"<SHA-256 hex of server leaf cert>"}`
TLS is trusted only for that fingerprint. No trust-all bypass. Cleartext is disabled.

## Server contract the app expects
- POST /v1/device-pairings/complete {token} -> {device_credential}
- POST /v1/enrollments {display_name, notice_version, authorized} -> {enrollment_id}
- POST /v1/enrollments/{id}/samples (multipart "file", header Idempotency-Key) -> {status: accepted|rejected, reason_code, message}
- POST /v1/enrollments/{id}/finalize
- GET  /v1/enrollments/{id} -> {state: processing|active|failed, recognition_ready: bool, message}
- DELETE /v1/enrollments/{id}
Server must apply JPEG EXIF orientation. Photos live only in app-private noBackup storage and are deleted after the server answers.

## Test export (optional)
Tick "Keep copies for testing" on the home screen before starting. Each captured photo is also copied to the app cache (not backed up).
"Share ZIP" bundles them into one `.zip` and opens the Android share sheet (WhatsApp, Drive, email...). "Delete copies" removes them;
they are also removed when the next enrollment starts or the device is unpaired. Off by default.

**Offline fallback:** if the server can't be reached when you tap Start enrollment, the app switches to offline capture automatically
(or tap "No server? Capture photos offline" on the pairing screen). Photos are saved on the phone only, nothing is uploaded, and you
share them as a ZIP. If an upload fails mid-enrollment, that photo is also kept locally even with the checkbox off. These are real face photos: only share them with the participant's consent.

## Not included yet
Person list/re-enroll/delete screen, WorkManager background retry, on-disk image encryption (EncryptedFile), certificate/credential expiry.
