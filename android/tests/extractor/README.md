# Extractor offline regression suite

`TestExtractor.java` is a plain Java 8 main class in package `com.douyinclip.mobile`.
Compile it together with `DouyinExtractor.java` and a standalone Android-compatible
`org.json` implementation. Do not execute against the stub implementations in
`android.jar`.

Example (substitute local tool locations):

```text
javac --release 8 -encoding UTF-8 -cp json.jar -d classes DouyinExtractor.java TestExtractor.java
java -cp classes;json.jar com.douyinclip.mobile.TestExtractor path/to/test-work-directory
```

The suite generates deterministic metadata and HTML fixtures in memory, using
sample work ID `7715137957770968511`; these are synthetic test data, not a claim
that the sample has been successfully fetched live. It tests:

- Chinese share text, short links, numeric IDs, supported query IDs, duplicate
  links, HTTP upgrade, foreign/deceptive hosts, multiple works, profile/photo posts.
- Exact work ID selection among recommendations, metadata defaults, millisecond
  duration, H264 preference, height/bitrate ranking, bytevc2 filtering, immutable URLs.
- Balanced `_ROUTER_DATA`, raw/percent-encoded/HTML-escaped RENDER_DATA and
  NEXT_DATA wrappers, Chinese UTF-8, plus signs, and signed URL bytes unchanged.
- HTTPS and public endpoint policy, private IPv4/IPv6 and numeric aliases, and
  FakeIP `198.18.0.0/15` allowed only as a hostname's DNS answer.
- Byte-identical MP4 downloads, deliberately small reads, fallback after a
  Content-Length mismatch, unknown-length transfer, non-MP4 rejection, declared
  size above 2GB, private-address redirect rejection, stream/connection cleanup,
  cancellation while downloading and before starting, and partial-file deletion.

The download fixtures use a JVM-local HTTPS URL handler with numeric public
addresses. They do not open sockets or use DNS. No fixture requires a Douyin
account, cookie, network connection, external parsing service, or Android emulator.
The test process installs one URL handler factory, so run it as its own JVM.
Generated test outputs belong under `.build` and must not be shipped in the APK.
