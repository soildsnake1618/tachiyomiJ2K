# MangaNexus – Vietnamese AI translation

Based on upstream TachiJ2K and the supplied Gemini module, integrated into the Reader's active-page lifecycle.
MangaNexus has a separate application ID and a persistent private CI signing key. It installs alongside the earlier TachiJ2K AI build; back up that app before restoring your library into MangaNexus. Do not uninstall the original until verified.

## Usage
- Open a chapter; open the Reader's toolbar overflow menu and choose **Cài đặt Dịch AI**.
- Enter your own Gemini key, model and target language. Suggested: gemini-helium or gemini-3.8-flash for quality; gemini-3.5-flash-lite for economy. It is encrypted with Android Keystore; no key is built into the APK or repository.
- Select **Dịch AI** to consent to sending page images to Google. API usage may have costs.
- Use single-page or normal vertical/webtoon mode without border-crop, split/merged pages or animations. The initial implementation deliberately skips unsupported transformed images instead of misplacing overlays.
- Active page translation is aligned to source coordinates, cached locally by chapter/page/model/language, and up to three following pages are translated sequentially in the background; moving to the in-flight page reuses its request, while jumping elsewhere cancels obsolete work. Online images are queued at low priority if needed. Up to 24 dialogue pairs, preferentially from recent cached preceding pages, help preserve names and forms of address.

## Validation checklist
- Install beside the official release on an ARM64 Android device and open a locally authorized comic.
- Confirm Reader works with AI off; configure an API key privately, turn AI on and verify a Vietnamese bubble overlay.
- Zoom and pan; verify translation stays aligned. Change page quickly and confirm no stale translation is shown. Turn AI off and confirm the original page is unchanged.
- Reopen a translated page and confirm cache reuse. Retry a failed or rate-limited request without modifying original image.
- Reader does not support exact overlay geometry when pages are cropped, merged, split, or padded by a hinge. Animated images are excluded.

Compile verification via GitHub Actions is required before distributing the APK; runtime validation needs a device and authorized Gemini key.

CI uses the repository Actions secret MANGANEXUS_SIGNING_KEY (base64-encoded private Android debug keystore) for consistent future updates. Never commit the key.
