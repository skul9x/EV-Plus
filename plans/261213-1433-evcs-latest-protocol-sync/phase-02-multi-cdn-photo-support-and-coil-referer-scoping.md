# Phase 02: Multi-CDN Photo Support (`media.evcs.vn` WebP) & Scoped Coil Referer
Status: ✅ Completed
Dependencies: None (recommended execution after Phase 01)

## Objective
Add first-class support for EVCS's new `https://media.evcs.vn/{locationId}/{file}.webp` CDN host across URL validation/decoding, HTML detail fallback extraction, and Coil's OkHttp image pipeline with a host-scoped `Referer` interceptor, while preserving existing VinFast S3 (`cpo-prod-s3.vinfastauto.com`) and double-Base64 `media?file=...` token decoding.

## Scope
1. **Multi-CDN Direct Allowlist (`VinFastCdnUrlDecoder.kt`)**:
   - Explicitly allowlist both `cpo-prod-s3.vinfastauto.com` and `media.evcs.vn` with `http`/`https` scheme validation using `java.net.URI` (pure JVM safe).
   - Reject unsafe schemes (`javascript:`, `file:`, `data:`) and malformed host prefixes cleanly.
2. **HTML Fallback Photo Extraction (`EvcsStationNameResolver.kt`)**:
   - Expand `HTML_MEDIA_URL_REGEX` so HTML scraping captures `https://media.evcs.vn/...` URLs in `<img src>`, `data-src`, inline JSON, and `"media": [...]` blocks alongside `media?file=...` and `cpo-prod-s3.vinfastauto.com`.
3. **Host-Scoped CDN Referer Interceptor (`EvcsMediaRefererInterceptor.kt` & `EvPlusApplication.kt`)**:
   - Create an OkHttp `Interceptor` that attaches `Referer: https://evcs.vn/` **exclusively** when `request.url.host.equals("media.evcs.vn", ignoreCase = true)`, preventing `Referer` header leakage to VinFast S3 or unrelated third-party hosts.
   - Wire the interceptor into Coil's singleton `ImageLoader.callFactory` in `EvPlusApplication.kt` while keeping `.cache(null)` on OkHttp to avoid double disk caching.
4. **Comprehensive Test Suite**:
   - Create exactly one comprehensive file-based JVM test: `app/src/test/java/com/evcs/favorites/focus/EvcsMultiCdnPhotoAndRefererTest.kt`.

## Requirements
### Functional
- [x] **Direct CDN Fast-Path (`media.evcs.vn` & `cpo-prod-s3.vinfastauto.com`):** `VinFastCdnUrlDecoder.decode("https://media.evcs.vn/c.bni13294/20261130113721-01.webp")` returns the exact trimmed URL immediately without Base64 decoding or LRU cache churn, and `decodeList` preserves server order across mixed `media.evcs.vn` and `media?file=...` inputs.
- [x] **Scheme & Host Safety:** `VinFastCdnUrlDecoder.decode` returns `null` for unsafe schemes (`javascript:alert(1)`, `file:///etc/passwd`, `ftp://media.evcs.vn/a.webp`) and malformed blank tokens.
- [x] **HTML Extraction Coverage:** `EvcsStationNameResolver.extractPhotosFromHtmlBody` extracts `https://media.evcs.vn/...webp` URLs from both JSON `"media": [...]` arrays and raw HTML tags (`<img src="...">`, `data-src="..."`), preserving document order and deduplicating identical URLs.
- [x] **Host-Scoped Referer Injection:** `EvcsMediaRefererInterceptor` injects `Referer: https://evcs.vn/` if and only if `request.url.host` equals `media.evcs.vn` (case-insensitive) and no explicit `Referer` header is already present.
- [x] **No Header Leakage:** Requests to `cpo-prod-s3.vinfastauto.com`, `evcs.vn`, or deceptive hosts like `evil-media.evcs.vn` / `media.evcs.vn.attacker.com` do NOT receive the injected `Referer` header.
- [x] **Singleton Coil `ImageLoader` Integration:** `EvPlusApplication.newImageLoader()` registers `EvcsMediaRefererInterceptor` on the Coil `callFactory` OkHttp builder while preserving `.cache(null)` and the shared connection pool from `AppOkHttpClientProvider.getSharedClient()`.

### Non-Functional
- [x] **Zero Android Framework Dependencies in Decoder/Interceptor:** `VinFastCdnUrlDecoder` and `EvcsMediaRefererInterceptor` use `java.net.URI` and OkHttp `HttpUrl`, running natively in local JVM tests.
- [x] **Native WebP Support:** No additional image-decoder Gradle dependencies are introduced; Android API 26+ handles `.webp` natively through Coil `2.6.0`.
- [x] **Pre-compiled Regexes:** `HTML_MEDIA_URL_REGEX` remains compiled once in `EvcsStationNameResolver.Companion`.

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/util/VinFastCdnUrlDecoder.kt`**:
   - Add `private const val EVCS_MEDIA_CDN_HOST = "media.evcs.vn"` and `private val DIRECT_CDN_HOSTS = setOf(VINFAST_CDN_HOST, EVCS_MEDIA_CDN_HOST)`.
   - Add helper `internal fun isAllowedDirectCdnUrl(url: String): Boolean`:
     - Verify `url` starts with `https://` or `http://` (case-insensitive).
     - Parse `URI(url).host?.lowercase()` safely inside `runCatching` and return `host in DIRECT_CDN_HOSTS`.
   - In `decode(raw: String?)`: check `if (isAllowedDirectCdnUrl(trimmed)) return trimmed` as the fast-path before token extraction.
   - Update `extractToken(input: String)` / fallback so non-`http(s)` strings or empty-token URLs with unsafe schemes return `null` rather than passing through.

2. **Update `app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt`**:
   - Update `HTML_MEDIA_URL_REGEX` (line 155) to include `media.evcs.vn`:
     ```kotlin
     private val HTML_MEDIA_URL_REGEX = Regex(
         """(?:(?:https?://[^"'\s<>]+/)?(?:/)?media\?file=[^&"'<>\s]+|https?://(?:cpo-prod-s3\.vinfastauto\.com|media\.evcs\.vn)/[^\s"'<>]+)""",
         RegexOption.IGNORE_CASE
     )
     ```
   - Verify `extractPhotosFromHtmlBody(htmlBody: String)` continues collecting both `"media": [...]` JSON entries and regex URL matches in document order, followed by `VinFastCdnUrlDecoder.decodeList(rawCandidateItems.distinct()).distinct()`.

3. **Create `app/src/main/java/com/evcs/favorites/data/network/EvcsMediaRefererInterceptor.kt`**:
   - Implement a lightweight OkHttp `Interceptor`:
     ```kotlin
     package com.evcs.favorites.data.network

     import okhttp3.Interceptor
     import okhttp3.Response

     /**
      * Host-scoped OkHttp interceptor injecting the canonical EVCS Referer header
      * exclusively for requests targeting EVCS's media CDN (`media.evcs.vn`).
      */
     class EvcsMediaRefererInterceptor(
         private val targetHost: String = EVCS_MEDIA_HOST,
         private val referer: String = DEFAULT_REFERER
     ) : Interceptor {

         companion object {
             const val EVCS_MEDIA_HOST = "media.evcs.vn"
             const val DEFAULT_REFERER = "https://evcs.vn/"
         }

         override fun intercept(chain: Interceptor.Chain): Response {
             val request = chain.request()
             val host = request.url.host
             if (!host.equals(targetHost, ignoreCase = true) || request.header("Referer") != null) {
                 return chain.proceed(request)
             }
             val updatedRequest = request.newBuilder()
                 .header("Referer", referer)
                 .build()
             return chain.proceed(updatedRequest)
         }
     }
     ```

4. **Update `app/src/main/java/com/evcs/favorites/EvPlusApplication.kt`**:
   - Import `com.evcs.favorites.data.network.EvcsMediaRefererInterceptor`.
   - In `newImageLoader()`, attach `.addInterceptor(EvcsMediaRefererInterceptor())` to the OkHttp builder inside `.callFactory { ... }`:
     ```kotlin
     .callFactory {
         AppOkHttpClientProvider.getSharedClient()
             .newBuilder()
             .cache(null)
             .addInterceptor(EvcsMediaRefererInterceptor())
             .build()
     }
     ```

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/util/VinFastCdnUrlDecoder.kt` - Add `media.evcs.vn` direct CDN allowlist and strict scheme/host validation.
- `app/src/main/java/com/evcs/favorites/focus/EvcsStationNameResolver.kt` - Extend `HTML_MEDIA_URL_REGEX` to extract `media.evcs.vn` URLs from HTML fallback responses.
- `app/src/main/java/com/evcs/favorites/data/network/EvcsMediaRefererInterceptor.kt` - New host-scoped OkHttp `Interceptor` for Coil media requests.
- `app/src/main/java/com/evcs/favorites/EvPlusApplication.kt` - Register `EvcsMediaRefererInterceptor` in Coil `ImageLoader.callFactory`.
- `app/src/test/java/com/evcs/favorites/focus/EvcsMultiCdnPhotoAndRefererTest.kt` - New single comprehensive JVM test suite for Phase 02.

## Dependencies
- None (can be implemented independently after Phase 01).

## Constraints
- Do not add `Referer` header injection to `AppOkHttpClientProvider.getSharedClient()` globally; keep it scoped to Coil's `callFactory` builder and restricted by exact host match (`media.evcs.vn`).
- Keep `VinFastCdnUrlDecoder` free of Android `Uri` dependencies so JVM unit tests execute without Robolectric.
- Preserve Coil `2.6.0` `.cache(null)` configuration on OkHttp to avoid double disk caching.

## Acceptance Criteria
- [x] `VinFastCdnUrlDecoder.decodeList` handles mixed lists containing `https://media.evcs.vn/...webp` and `media?file=...` double-Base64 tokens, preserving exact server ordering.
- [x] `EvcsStationNameResolver.extractPhotosFromHtmlBody` extracts `https://media.evcs.vn/*.webp` URLs from HTML `<img>` tags, `data-src` attributes, and embedded `"media": [...]` JSON without dropping or duplicating entries.
- [x] `EvcsMediaRefererInterceptor` injects `Referer: https://evcs.vn/` for `media.evcs.vn` (including uppercase host variants) and leaves requests to `cpo-prod-s3.vinfastauto.com`, `evil-media.evcs.vn`, and `media.evcs.vn.evil.com` untouched.
- [ ] Existing `StationPhotoGalleryAndDecoderTest` and `MemoryCacheCdnAndLoggingHygieneTest` continue passing cleanly.

## Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/focus/EvcsMultiCdnPhotoAndRefererTest.kt`
Test cases to include:
1. `VinFastCdnUrlDecoder.decode` fast-path for `https://media.evcs.vn/c.bni13294/20261130113721-01.webp` and `https://cpo-prod-s3.vinfastauto.com/...` (asserting zero cache misses increment for direct CDN hits).
2. `VinFastCdnUrlDecoder.decodeList` with mixed real-capture list (`media.evcs.vn` + `media?file=...` double-Base64 token from `C.BNI11059`), asserting order preservation and decoding correctness.
3. Unsafe URL rejection (`javascript:`, `file://`, malformed URIs) returning `null`.
4. `EvcsStationNameResolver.extractPhotosFromHtmlBody` parsing HTML containing `<img src="https://media.evcs.vn/...">`, `data-src="https://media.evcs.vn/..."`, embedded `"media":[...]` JSON, and `cpo-prod-s3` URLs, verifying order and deduplication.
5. `EvcsStationNameResolver.resolveStationPhotos` end-to-end with `MockWebServer` serving an HTML detail page containing `https://media.evcs.vn/...webp` images.
6. `EvcsMediaRefererInterceptor` tested with real OkHttp `Interceptor.Chain` / `MockWebServer`:
   - Matching host `media.evcs.vn` -> adds `Referer: https://evcs.vn/` (or preserves pre-existing custom `Referer`).
   - Non-matching hosts (`cpo-prod-s3.vinfastauto.com`, `evil-media.evcs.vn`, `media.evcs.vn.attacker.com`) -> no `Referer` added.

---
Next Phase: [phase-03-charging-telemetry-enrichment-and-protocol-migration.md](./phase-03-charging-telemetry-enrichment-and-protocol-migration.md)
