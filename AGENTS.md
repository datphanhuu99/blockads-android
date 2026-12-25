# Agent Rules

See [GEMINI.md](./GEMINI.md) for the complete rules and development guidelines for this repository.
Detailed rules are also available in [.agents/rules/](.agents/rules/).

## Tóm tắt cho agent (TL-12)

**Mục đích**: Fork BlockAds, ứng dụng Android chặn quảng cáo/tracker bằng VPN cục bộ + DNS filter trên máy, không telemetry.

**Stack**: Kotlin + Jetpack Compose (M3), Room, DataStore, Koin; engine Go `tunnel/` biên dịch bằng gomobile thành `tunnel.aar`; Gradle.

**Build/test**
```sh
/mnt/workspace/datphan/project/_docker/build.sh blockads            # APK fdroid debug
/mnt/workspace/datphan/project/_docker/build.sh blockads tunnel     # build lại tunnel.aar
/mnt/workspace/datphan/project/_docker/build.sh blockads testFdroidDebugUnitTest
```
APK ra `_out/blockads/`. Đổi `tunnel/*.go` thì build lại tunnel.

**Test UI**: cài APK lên emulator/thiết bị, chụp `adb exec-out screencap -p`; Compose có `@Preview` sáng/tối.

**Bản đồ**: `app/` (UI, ViewModel, MVI), `blockadstv/` (bản TV), `tunnel/` (Go), `rules/`, `scripts/`, `docs/`, `fastlane/`, `metadata/`, `.agents/rules/`.

**Bỏ qua khi đọc**: `build/`, `dist/`, `dev-signing/`, `ISSUES_*.md`, `REPORT-*.md`, `NOTES-*.md`, `fastlane/`, `metadata/`.

**Lệch chuẩn**: fork `pass-with-high-score/blockads-android` (remote `origin`; bản của mình ở `fork`); giữ MVI + giới hạn 500 dòng/file theo `GEMINI.md`, chỉ áp chuẩn chung cho phần thêm.

## Ký APK
Debug ký bằng `dev-signing/dev.keystore` (gitignored, KHÔNG mất). Worktree/clone mới phải chép file này vào, nếu không Gradle ký bằng Android Debug key → không cài đè được, phải gỡ app (mất dữ liệu). SHA-256 đúng: `f7abdbd0…7a22e8`.
