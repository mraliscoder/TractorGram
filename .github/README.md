# Release workflow

`workflows/release.yml` builds pushes to `tractorgram-changes`, verifies the
signed universal APK, and uploads the versioned APK and `update.json` with
[`SculkDev/upload-artifact-to-s3`](https://github.com/SculkDev/upload-artifact-to-s3).
S3 download links and SHA-512 hashes appear in the workflow run summary.

Configure these repository Actions settings:

| Type | Name | Value |
| --- | --- | --- |
| Secret | `S3_CONNECTION_STRING` | `[https://]ACCESS_KEY:SECRET_KEY@HOST[:PORT]/BUCKET` |
| Variable, optional | `S3_REGION` | Signing region; defaults to `us-east-1` |
| Variable, optional | `S3_PUBLIC_BASE_URL` | Download URL of the bucket root, including the bucket path when needed |

The bucket must exist and the credentials must allow uploads. Summary links
require a bucket policy or download gateway that permits reads. Configure
retention on the bucket; the workflow no longer sets GitHub artifact retention.

The same job downloads every S3 artifact and compares its size and SHA-512
with the local file and action output before publishing to GitHub Releases.
It preserves the `app.apk` alias, versioned APK,
`update.json`, commit and digest checks, and post-publication download checks.
No files pass through GitHub Actions artifact storage. The job requires
`contents: write` to create the release.

If the version's tag already exists, the workflow confirms that it has a
published stable GitHub release and leaves its tag and assets intact. The new
build remains available in S3. Increment the app version to publish a new
GitHub release. An existing tag without a published stable release fails the
workflow for investigation.
