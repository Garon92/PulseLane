# PulseLane development

- User language: Czech. Offline Android rhythm game, inspired by three-lane play.
- **One PulseLane.** Code, releases and APKs live in `Garon92/PulseLane` and nowhere else: no forks, public copies or second repositories.
- **The newest APK is always on GitHub.** A release is finished only when `bash scripts/publish.sh` has passed: it pushes `main`, creates the release `v<version>` with the APK named exactly `PulseLane.apk` and downloads it back. garon.cz and the README take it from `https://github.com/Garon92/PulseLane/releases/latest/download/PulseLane.apk`, so keep the names of the repository and the file, and never leave the newest release as a draft or pre-release.
- **The repository is public, history included.** Never commit imported music, song lists and links, recordings, APKs (they belong to Releases), signing keys, anything from `.local/`, names of people, e-mail addresses or home paths. Song titles of the private corpus are written as letters (`[A]` to `[O]`, the key is in `.local/docs/SONG_SOURCES.md`). `scripts/check-public.py` checks every push; turn it on in each clone with `git config core.hooksPath scripts/hooks`.
- Commits are by `Garon92 <19699495+Garon92@users.noreply.github.com>`, unsigned. Set it in the clone (`git config user.name`, `user.email`, `commit.gpgsign false`); the computer's global git identity must not appear here.
- Read `docs/PRODUCT.md` and `docs/STATUS.md` before changing scope. The owner's plan, the loop's state, the song list and older history are local notes in `.local/docs/`; "Task 8.10" in comments refers to `.local/docs/LOOP.md`. Git history up to 0.31.0 is in `.local/zaloha/`.
- Target Samsung S23 Ultra speakers and other recent Android phones; responsive layout and manual sync calibration.
- Never launch a visible emulator or play audio on the host. Use `scripts/emulator.sh`; do not change the user's system volume, focus, mouse or keyboard.
- Keep builds to two workers; use the pinned wrapper and `source scripts/env.sh`. Stop this project's emulator when done testing.
- Local SDK, caches, recordings and imported songs stay ignored. Do not upload audio or signing keys to GitHub.
- Four difficulties: easy, normal, hard, extreme. Charts are deterministic for canonical PCM, difficulty, generator version and explicit variant. Repeated music can use different patterns by occurrence/stage.
- Aim for five musically motivated stages with increasing difficulty. Avoid impossible two-thumb patterns. Silence must not generate fake notes.
- Unit tests must check known timing and gameplay invariants; add actual Android decoder/import tests, not only autoplay.
- Provider references are not imported playable audio. See `docs/LINK_IMPORT.md`; no misleading download/import success.
- Do not mark the whole game ready after scaffolding or synthetic tests. Keep verified capabilities and remaining work explicit in `docs/STATUS.md`.
