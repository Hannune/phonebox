# Voice chat test samples

`ko1.wav` .. `ko5.wav` are short recordings of spoken Korean, used by the voice chat widget's built-in
speech-to-text self-test to feed real audio through the chosen engine without a microphone. `ko.json` holds
each file's Korean transcript (and `../www/widgets/voice-chat.js`'s `VOICE_TEST_FALLBACK` mirrors it) so the
test can show expected vs. recognized text; the sentences are fixed audio content and are not translated.
