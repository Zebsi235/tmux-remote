# Live transcript and microphone activity

Design notes for the next call screen, based on the voice rc8 build. Implementation and build are deferred pending the whole-app review.

- Measure the level of the existing 16 kHz microphone samples. Drive the indicator from the same capture ranges that can submit words. Loading, playback and its echo tail need visibly distinct states. Keep animation idle when the call screen is hidden.
- Keep accepted text and Vosk's current partial separately. Replace the partial as recognition revises it. Keep the final wording visible through the pause and send acknowledgement. Discarded speech must never appear as accepted text.
- Give the listening state a plain label alongside the reactive pixel orb. Use large, high-contrast type and keep the latest words in view in portrait and landscape. A simple level bar can use the same microphone data.
- Preserve the existing send and drop sounds, vibrations and drop reason. Check boundaries with a simulated playback tail, revised partials, reconnect, screen-off/resume and both audio routes before a handset trial.
