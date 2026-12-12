# Independent review brief: ByeByeDPI Android strategy orchestrator

You are being asked to review an anti-censorship measurement/orchestration system and propose improvements. You do **not** have repository access; this document is self-contained. Relevant Kotlin source files are included verbatim at the end.

## What the app is

ByeByeDPI is an Android app that runs a local DPI-evasion proxy/VPN using command-line strategy strings such as:

```text
-f-1 -Qr -a1 -At,r,s,c -r1+s -d8+s -a1
-o1 -r-5+se -a1
-d1 -s1+s -d2+s -s3+s -d6+s -s12+s -d14+s -s20+s -d24+s -s30+s -a1
```

The user is in Russia. The practical goal is not an abstract score: YouTube/video, Discord, Instagram, Telegram and ordinary blocked sites should actually work on home Wi-Fi and Beeline mobile. The app runs on an unrooted Pixel 8 Pro. It can start a local SOCKS proxy in a separate native process, or run a VPN service. Tests probe HTTP/HTTPS sites through that local SOCKS proxy.

## What changed since the earlier brief

Several externally identified measurement bugs have already been fixed. Review the current source, not the old assumptions:

1. `HttpURLConnection` probing was replaced with explicit direct/SOCKS TCP + TLS sockets. Requests send `Accept-Encoding: identity`, `Range`, and `Connection: close`; responses manually parse status lines, headers, chunked bodies, content-length bodies and EOF-terminated bodies.
2. Probe outcomes are now classified as `SUCCESS`, `PARTIAL`, `TRUNCATED`, `HTTP_REACHABLE`, `DNS_ERROR`, `TLS_ERROR`, `CONNECT_ERROR`, `TIMEOUT`, etc. Valid HTTP 3xx/4xx responses count as reachability evidence instead of automatic DPI failure.
3. HTTP redirects are followed manually (up to two same-protocol or upgraded redirects) so small canonical redirects no longer masquerade as content success.
4. Probes now run on a bounded dedicated executor with sockets closed on timeout, instead of allowing hanging baseline/probe requests to accumulate indefinitely in shared `Dispatchers.IO`.
5. The direct baseline concurrency was reduced to 2-8 rather than 50 simultaneous unbypassed requests.
6. The test now captures the active command and resume mode before stopping the real service, waits for a validated non-VPN physical network, and only then identifies the network/discovers endpoints.
7. Engine startup uses an engine mutex, a dynamically allocated loopback port, and SOCKS readiness polling instead of blind fixed-port startup sleeps.
8. Quick screening is service-stratified across GoogleVideo/YouTube, Discord, Instagram, Telegram, X/Twitter, other blocked sites, plus three open canaries where available.
9. Repeated passes are pooled by exact successes/trials rather than logical-OR merging or best-of-two cherry-picking.
10. Full validation and confirmation now disable early abandonment. The active incumbent and the best historical full winner are pinned into the finalist set. At restore time the fresh same-run full-validation winner is compared with the fresh same-run result for the active command; auto-switching uses a 5-point hysteresis.
11. Profile measurement version is now 3, intentionally invalidating old measurements after the probe semantics changed. Full-zero suppression has a 6-hour TTL instead of being permanent.
12. A Cheburcheck-inspired controlled-probe mechanism was just added: selected service SNIs/Host headers are sent to fixed public speed-test servers and must sustain at least 64 KiB. Each endpoint is first validated with a benign control SNI/Host on the same IP; if that control download cannot sustain 64 KiB directly, the corresponding service probes are removed for the run. Current endpoints use public Hetzner, OVH and Linode speed-test servers.

## Current orchestration design

The implemented flow is approximately:

1. Stop the active VPN/proxy service after capturing the incumbent command and resume mode.
2. Wait for a validated physical non-VPN network, then identify it (`wifi:<ssid>` or cell network) and load per-network history.
3. Discover the network's dynamic GoogleVideo cache node through `redirector.googlevideo.com/report_mapping` when possible.
4. Prepend controlled sustained-download probes for major services.
5. Measure direct access without bypass, then exclude directly reachable sites except a few open canaries.
6. Quick-screen every strategy candidate on a stratified set of 14 high-value sites with one request per site.
7. Recheck up to eight low quick-screen results once, pooling repeated pass counts rather than taking the maximum.
8. Generate adaptive mutations from quick-screen leaders.
9. Full-validate only 4-8 finalists, always including the active incumbent and best saved full winner where possible.
10. If the strongest finalist reaches the confirmation threshold, measure it again without early abandonment.
11. Store per-network full/quick measurements using measurement version and corpus hash.
12. Restore the original service. In auto mode, apply a fresh full-validation winner only when it beats the fresh active-incumbent measurement by at least 5 points, or when the incumbent was not full-validated.

The full current implementation is included below. Do not assume this design is correct; critique it.

## Recent empirical observations that matter

These are real observations from the current development line:

- In the first raw-socket smoke run, detailed outcomes immediately exposed a measurement problem: `discord.com` truncated after about 13.6 KiB and `x.com` after about 9.8 KiB, while multiple small redirect/4xx endpoints counted as passes with zero payload bytes. This is exactly why sustained-download probes and redirect handling were added.
- Before raw-socket probing, the app could not distinguish TLS reset, timeout, redirect, 4xx reachability, a complete tiny response, or a middlebox cutoff. `/generate_204` still proves reachability only, not media throughput.
- A prior run showed a fresh 78% full-validation winner being ignored because a stale historical 86% incumbent was trusted. That lifecycle bug motivated incumbent revalidation, pinning, and fresh-winner hysteresis.
- Earlier controlled validation had direct baseline open counts varying by network state. On one Wi-Fi run 8/117 sites loaded directly and 50 comparison sites remained after dead/open filtering; corpus composition changes over time.
- A previous strong strategy reached high full scores on watch pages and metadata but failed `rr*.googlevideo.com/generate_204`, `manifest.googlevideo.com/generate_204`, and YouTube signaling endpoints. High page reachability does not prove actual media streaming.
- Early zero cliffs have not been definitively attributed yet. Possible causes remain VPN teardown residue, direct-baseline-induced DPI/conntrack effects, per-strategy adaptation, stochastic blocking, or engine startup races. The first controlled-probe attempt also showed why endpoint validation matters: fixed Hetzner/OVH IP probes failed almost universally through the proxy, and one controlled Discord probe was already open directly, meaning it could not discriminate DPI evasion at all. In the validated follow-up run all three control endpoints (Hetzner, Linode Frankfurt and current OVH) failed the direct 64 KiB validation, so every controlled service probe was correctly removed for that network. This does not mean the method is wrong; it means the endpoint set is not yet suitable for this ISP/network.
- In the partial latest Wi-Fi validation, the new weighted truthfulness model visibly changed rankings: `-f-1+sm -t7 -m2 -a1` had 9/14 raw quick successes but only 41% measured score because GoogleVideo/media targets still failed. `-o1 -r-5+se -a1` reached 31% weighted with 8/14 raw quick successes near the end of the quick pass. `x.com` was especially diagnostic: across 18 quick measurements it truncated roughly 8-14 KiB or timed out and never sustained 32 KiB.
- That validation was stopped after 56/59 quick screens because the phone had to be unplugged. It did not reach rechecks, adaptive mutation, full validation, confirmation, or restore-time winner selection, so those paths remain unvalidated in the latest build.
- The desktop network used for some local experiments is behind a VPN, so desktop reachability results are not clean Russian-ISP evidence. Pixel 8 Pro measurements are authoritative.
- YouTube InnerTube/player extraction is unreliable in practice: an `ANDROID_VR` player request currently returned `LOGIN_REQUIRED` with no direct media URL from the development network. Treat that approach as unproven.

## Current known/suspected problems

Treat these as hypotheses to evaluate, not established truth:

1. Controlled sustained probes are promising but newly implemented. Their hosts may be unavailable from some networks, host-header behavior may vary, and public speed-test endpoints should not be overloaded.
2. Small valid HTTP responses still have ambiguous meaning. `HTTP_REACHABLE` responses now receive half credit, valid 204/tiny complete responses are classified as reachability rather than content success, and scores are weighted by service tier (media/googlevideo 30%, YouTube core 15%, Discord+Instagram 25%, Telegram/X/Facebook 20%, long tail 10%, normalized over categories present). This is still a hand-chosen utility, not a validated model.
3. Quick-screen and full-validation scores are still largely unweighted across services. Controlled probes improve byte truthfulness but do not yet implement explicit tiered YouTube/Discord/media utility.
4. There is still no beta-binomial confidence model, exponential evidence decay, shock demotion based on repeated fresh failure, or per-tier posterior state.
5. Quick-screen negative evidence does not overwrite an existing full measurement, so stale high scores can survive longer than they should. Lifecycle pinning forces same-run revalidation, but passive freshness is weak.
6. Generic `wifi` migration remains fragile; Android SSID availability and network identity are unreliable.
7. Confirmation currently focuses on the strongest finalist rather than symmetrically confirming all finalists in interleaved order.
8. Adaptive mutation now avoids the most blatant protocol-confusion bugs: TLS SNI flags (`+s/+sm/+se`) are not mutated into HTTP Host flags (`+h/+hm/+he`), `-f-1+sm`-style fake offsets parse correctly, and fake TTL mutation is constrained to 2..10. It is still not a real ByeDPI AST/semantic model and does not synthesize multi-group `-A` fallback strategies from complementary specialists.
9. `serverAbrStreamingUrl`/`videoplayback` validation is unresolved. Real media throughput is still the largest service-truthfulness gap after controlled cutoff probes.
10. Direct baseline cost is significant and may still perturb the first strategy, even at reduced concurrency.

## Questions for independent reviewers

Please answer with concrete, implementable reasoning rather than generic advice. If something is uncertain, label it as uncertain.

1. **Controlled probes:** Is the fixed-speedtest-server + spoofed-SNI/Host method a sound controlled measurement of SNI/TCP cutoff behavior? What are the ethical, reliability, cache/CDN, TLS, or host-header pitfalls? Which additional stable endpoints would you use?
2. **Outcome scoring:** How should `SUCCESS`, sustained 64 KiB, complete tiny responses, redirects, valid 4xx, partial reads, and 10-26 KiB truncations be weighted? Should the objective represent network reachability, user-perceived service usability, or a hybrid?
3. **Measurement truthfulness:** How would you design a statistically meaningful but cheap scoring model under time-variable censorship? Consider repeated probes, beta-binomial confidence, decay, shock demotion, incumbent revalidation, negative evidence, and hysteresis.
4. **Warm-up/order effects:** What controlled experiments would distinguish VPN teardown/proxy warm-up contamination, direct-baseline contamination, DPI adaptation, per-strategy ordering artifacts, and random failure?
5. **Real YouTube validation:** Without logging into YouTube and without a browser farm, what practical ways exist on Android to validate actual video streaming rather than `/generate_204`? Can player APIs, large static assets, range requests, WebView PO-token minting, or Media3/ExoPlayer be used? What are the proof-of-origin/token constraints?
6. **Scoring:** How should targets be weighted across YouTube media, YouTube metadata/images, Discord, Instagram, Telegram, X cutoff behavior, open canaries, and long-tail sites? Should the objective be weighted, lexicographic, or gated?
7. **Dead sites:** What is a better alternative to marking unreachable sites dead after one finalist round? Consider repeated runs, failure taxonomy, endpoint classification, DNS/TCP/TLS distinctions, and sampling quarantined sites for recovery.
8. **Search strategy:** Given 50-60 initial command strings and noisy measurements, what search algorithm would you use? How should equivalent/near-duplicate strategies be canonicalized and deduplicated?
9. **Mutation semantics:** From the included mutator and examples, identify invalid, redundant, or misleading mutations. What semantic model of ByeDPI flags is needed? How should complementary multi-group `-A` fallback strategies be synthesized?
10. **Parallelism:** Is parallel testing of multiple strategy engines worth the risk of DPI/rate-limit interference? If yes, how would you isolate worker processes and control contamination? If no, why?
11. **Novel ideas:** What are we missing entirely? Ideas can include TTL estimation, DPI fingerprint pre-scans, passive real-world feedback, per-service hostlist routing, QUIC/UDP-443 policy, DNS poisoning detection, endpoint diversity, or user-level validation.

## Desired response format

Please structure the answer as:

1. Top critical flaws in the included implementation, ordered by importance.
2. A concrete recommended measurement/scoring algorithm with pseudocode.
3. A small controlled experiment plan to distinguish measurement artifacts from real DPI adaptation.
4. Best available approach to real YouTube streaming validation, with alternatives ranked by practicality.
5. Search/mutation improvements, including what not to do.
6. Any novel high-upside ideas, clearly marked speculative or practical.

## Included source files
