# Audible download limit — ongoing investigation

**Status: open, long-term.** This is a standing question, not a task with an end
date. Every change that touches Audible should be weighed against it, and every
request log the user shares should be read with it in mind.

**The question:** what exactly makes Audible refuse our download (license)
requests with `[Ownership] CustomerThrottled`, how long does it last, and what
lifts it?

Background and history: [AUDIBLE_DOWNLOAD_ISSUE.md](AUDIBLE_DOWNLOAD_ISSUE.md).

## What we know

- The refusal is a `200` from `POST /1.0/content/{asin}/licenserequest` with no
  `offline_url` and `license_denial_reasons` containing
  `[Ownership] CustomerThrottled` (the membership/AYCL reasons are noise).
- Library fetches (`/1.0/library`), catalog lookups and activation bytes keep
  working while license requests are refused.
- Downloading the same title from the audible.com website keeps working
  (v0.119 adds an in-app fallback for this).
- Other clients (Libation, audible-cli, Oahu) started seeing the same refusal
  around 2026-09-02. No official limits are published.

## What we don't know (hypotheses to test)

- **Count-based:** N license requests per hour/day per account? Per device
  registration?
- **Rate-based:** requests too close together (bursts) regardless of total?
- **Failed requests count too:** does each refused request extend the block?
- **Duration probe:** after a refusal, automatic license
  requests (pending retries, the server backup) wait 1 day, then 2, 4, 8, 16, 32
  days, doubling with each refusal. A success returns to the normal schedule but
  keeps the last wait, so the next refusal starts there. Requests you make yourself
  (tapping download, "Back up next Audible book now") still go out, and their result
  counts the same way. `throttled` events name the wait; `backoff-cleared` marks the
  first success.
- **Other endpoints count:** do library syncs, catalog lookups (Book details
  screen, series lists) or token refreshes add to the limit?
- **Client identity:** device type, User-Agent, request body (see "Ideas not yet
  tried" in the issue doc). Does a fresh device registration reset it?
- **Duration:** how long after the last refusal does the first success come?
- **Website vs API:** do website downloads count against the API limit?

## Data we collect

Every interaction with Audible/Amazon is written to a saved log that survives
restarts (`AudibleRequestLog`, `files/audible_requests.log`, ~2 MB, then one
older file is kept). Settings → View Debug Log → **Audible log** copies the
latest 3000 lines.

Tab-separated: `time  source  method  host  path  status  ms  bytes  note`

- Sources: `api` (every request from the app's HTTP client — license, library,
  catalog, chapters, auth/token refresh, activation bytes, audio download — one
  line per redirect hop), `website-download` (the .aax download from the website),
  `webview-website` / `webview-signin` (pages opened in the in-app browsers),
  `event` (app start with version, `download-requested`, `license-denied` with
  every reason, `throttled`, `pending`, `retry-run`).
- Query strings are not recorded (they can contain signed tokens); paths keep the
  ASIN.

**Rule:** any new code that talks to Audible or Amazon must show up in this log.
Requests through the shared Ktor `HttpClient` are logged automatically; anything
else (`HttpURLConnection`, WebViews, another HTTP client) must call
`AudibleRequestLog.request()` itself. Notable decisions (throttle detected,
retry scheduled) should be `event()` lines.
**Rule:** Every connection attempt to audible should be saved to a file in this
git repository for analysis ([audible-request-log.tsv](audible-request-log.tsv), merged without duplicate lines). Whenever a log is shared it should be scanned for
connection information to update this file while taking care not to copy the 
same connection attempt more then once.

## How to analyse a log

For each `license-denied … CustomerThrottled` event, look back over the
preceding hours: count license requests (`POST …/licenserequest`), all `api`
requests, their spacing, and the time since the previous success. For each
first success after a block, note how long the block lasted and what happened in
between. Record conclusions below with the date and app version.

## Findings

| Date | Version | Observation | Conclusion |
|------|---------|-------------|------------|
| 2026-10-20 | v0.107 | Throttled after little recent downloading; library still works | Not just download volume (unconfirmed) |
| 2026-10-26 | v0.120 | Request log added | — |
| 2026-10-26 | v0.120 | While the API refused license requests, the website's `/library/download?asin=…&codec=AAX_44_128` answered normally — with `AUDIBLE_KINDLE_DOWNLOAD_ERROR` "not supported for full audio file download, please download individual parts" for a long title (Chrysalis, Books 1-3) | Website downloads aren't blocked by the API limit; long titles must be fetched in parts (v0.121 reads the part links from the library page) |
| 2026-10-27 | v0.125 | Website download of a 5-part title (Chrysalis, Books 1-3, `B0CS3XXW7C`) succeeded while the API was limited. Each "Part N" row on the desktop library page opens `/library/download?asin=<part ASIN>&codec=AAX` — every part has its own ASIN (`B0CS52NYXV`, `B0CS58G5PQ`, …) — which redirects to `cds.audible.com/download` (200). 5 downloads in ~6 min, ~1.5 GB, no refusals | Website downloads still unaffected by the API limit; five back-to-back website downloads didn't trigger anything |
| 2026-10-30 | v0.121–v0.124 | Request log 10-26 13:16 → 10-29 13:36 (log as pasted stops there). Refused at 10-26 13:16, 13:56 and 15:02 (automatic retries 40 min and 66 min apart); after the 16:45 website download cleared the pending book, **no license requests at all** for ~70 h. The next one, 10-29 13:36:40 (debug log), was still refused `CustomerThrottled` | The block lasts at least ~3 days and doesn't need repeated requests to keep it going — so it is not "each refusal extends it by 15 min". Rules out a short rolling window (minutes–hours) |
| 2026-10-30 | v0.124 | 10-29 13:36:08–13:36:38: series sync made ~150 catalog requests (`/catalog/products/{series}` + `/catalog/products?asins=`) ~150 ms apart, all `200`; the license request 2 s later was refused | Catalog bursts aren't refused themselves. Can't tell whether they count toward the license limit — the account was already blocked. Worth pacing them anyway |
| 2026-10-30 | v0.121–v0.124 | Website `/library/download` for the whole 5-part title (`B0CS3XXW7C`) → `cds.audible.com/download` `500` three times (13:16, 13:20, 13:51); per-part downloads at 16:45 all `200` | Confirms the earlier finding: long titles only download from the website in parts |
| 2026-10-30 | v0.124–v0.207 | Full request log to 10-30 16:33. Confirms the 10-29 13:36:40 refusal (`B0CRSC3RQF`, 1st try for that title) with no license request since 10-26 15:02. 14 s later the website download of the same title (`codec=AAX_44_128`, one file, 1.03 GB) worked. No license requests since, so nothing yet on when the block ends | Block ≥ 3 days 0 h with only 4 refused requests in it. Website downloads still unaffected. Next license request will show whether it has lifted |
| 2026-10-30 | v0.204 | Series syncs at 10-29 18:42 (2 series) and 10-30 16:09 (~150 catalog requests in 30 s) all `200`. Opening the Audible tab fetched `/1.0/library` twice 2 s apart (16:25:22, 16:25:24) | Catalog bursts still never refused. The double library fetch is avoidable traffic (v0.206 spaces catalog requests 1 s apart) |
| 2026-11-02 | v0.207 | Debug log: license requests refused `CustomerThrottled` on 10-31 14:10 (`B0D4W3331P`, first try for it) and 11-02 14:58 (`B0CS3XXW7C`); one request each, days apart. Website downloads right after both worked (one broke off mid-file on a bad connection — not a refusal) | Still blocked ~7 days after 10-26 13:16 (and refusals go back to 10-20) with only ~6 license requests in that time. Spacing requests out by days doesn't lift it |
| 2026-11-11 | v0.207–v0.203(br) | Request log 10-26 → 11-11 11:10. 11-02: four refusals (14:58, 17:06, 17:26 automatic retry, 21:02), each followed by working website downloads (5-part title, all `200`). Then **no license requests for 8 days 14 h** (11-02 21:02 → 11-11 11:10); the next one (`B0H4LKXP2C`, first try for that title, from the server backup's "Back up now") was still refused `CustomerThrottled` | Still blocked ≥ 16 days after 10-26 (≥ 22 days counting the 10-20 refusals). A long, completely quiet gap doesn't lift it, so it isn't a cooldown of days or a couple of weeks; it looks like a lasting flag on the account or this device registration |
| 2026-11-11 | v0.212–v0.203(br) | In that 8-day gap the only API traffic was three series syncs (~160 catalog requests each, 11-04, 11-07, 11-10) and two `/1.0/library` fetches, all `200`. No `api.amazon.com` token or register calls appear in the whole log | Catalog/library traffic isn't refused and probably isn't what keeps the block going. Untested: whether a new device registration resets it |
| 2026-11-11 | v0.203(br) | The server backup's Audible pass downloads only through the API license request | While the account is blocked, the backup can't fetch any Audible book that isn't already on the phone; it needs the website-download path to make progress |
| 2026-11-18 | v0.206(br) | Debug log: "Back up now" (a forced request) at 11-18 11:22:40 for `B0H4LKXP2C` refused `CustomerThrottled`, 7 days after the previous refusal (11-11 11:10) with no license requests in between. The new backoff set the next automatic try to 11-19 11:22 (1 day) | Still blocked ≥ 23 days after 10-26 (≥ 29 days counting 10-20). Week-long quiet gaps don't lift it either |
| 2026-12-07 | v0.206(br)–v0.314 | Request log 10-26 → 12-04 (2519 lines, now kept in `audible-request-log.tsv`). Ten more refusals since 11-18: 11-18 17:45, 11-20 20:49, 11-22 15:17, 11-25 14:06, 11-25 18:40, 11-28 16:42, 12-01 17:25, 12-04 20:58 (plus 11-16 ×2, 11-18 ×2). Every one was a download the user tapped (one request each, days apart, all first tries for their titles); the automatic backoff reached 32 days and sent nothing on its own | Still blocked ≥ 45 days after 10-20. Single, well-spaced, user-initiated requests never succeed: consistent with a lasting flag, not a rate or count window |
| 2026-12-07 | v0.211–v0.314 | 11-20 20:49 refusal listed the reasons differently: `Ownership:RequesterEligibility` and `AYCL:CustomerThrottled` (every other refusal has `Ownership:CustomerThrottled`) | Only once; noted in case Audible's reason layout matters later |
| 2026-12-07 | v0.307–v0.314 | Website downloads right after each refusal: 10 titles 11-18 → 12-04, every `/library/download` → `302` → `cds.audible.com/download` `200`. One `403` (11-25 15:57) was a resume ~1 h 50 min after the link was issued | Website downloads remain unaffected by the API block. The signed file link expires within ~2 h (v0.310 fetches a fresh one to resume) |
| 2026-12-07 | v0.314 | Each tapped download still sends one license request first, which is always refused before the website fallback runs | While blocked, tapping download adds a refused request every time; going straight to the website while the backoff is active would stop adding to whatever Audible counts |

| 2026-12-08 | v0.314 | Request log to 12-08 08:27: no license requests since 12-04 20:58. Website backup tried `B0H37B8PZJ` (The Years of Apocalypse) twice: the library page has no Download link for it (its row carries `collectionIds=[__AYCL]`), and the direct `/library/download` → `302` → `cds.audible.com/download` `403` `AUDIBLE_KINDLE_DOWNLOAD_ERROR` "No Library Record Found for user." | Not the API block and not a refusal: an Audible Plus (AYCL) title the account no longer has rights to (the license refusals list "Customer is not part of any plans"). The website backup took it for a lost sign-in; v0.319 skips such titles |
| 2026-12-11 | v0.321 | Request log 12-08 → 12-11. The scheduled backup now downloads through the website in the background (saved sign-in, no screen): ~50 titles fetched in three overnight runs (12-08 22:32–23:10, 12-09 03:59–04:47, 12-10 22:00 → 12-11 00:xx), each `/library/download` `302` → `cds.audible.com/download` `200`, a few minutes apart. Many `codec=AAX_44_128` links answer `500`, and the same title's plain `codec=AAX` link then answers `200`; `403`s are titles with no library record (Plus). One license request (12-09 20:08, user tapped download) was still refused `CustomerThrottled` | Background website downloads work at a steady pace with no refusal and no sign-in prompt so far. The API block is ≥ 50 days old. `AAX_44_128` isn't offered for every title: the plain `AAX` fallback is needed |
