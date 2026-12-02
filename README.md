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

## Not included yet
Person list/re-enroll/delete screen, WorkManager background retry, on-disk image encryption (EncryptedFile), certificate/credential expiry.
