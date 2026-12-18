"""Exercise the Android Python bridge and the English speech request without paid services."""
import os
import unittest
from importlib import import_module
from unittest.mock import patch

import httpx
from PIL import Image

import freefall_android
from freefall.audio.stt import OpenAITranscription, GeminiTranscription
from freefall.brain.prompt import system_prompt


class VoiceIntegration(unittest.IsolatedAsyncioTestCase):
    async def test_english_transcription_sends_language_and_wav(self):
        def recognize(request):
            self.assertEqual(request.method, "POST")
            self.assertTrue(request.url.path.endswith("/audio/transcriptions"))
            body = request.read()
            self.assertIn(b'name="language"\r\n\r\nen', body)
            self.assertIn(b"RIFF", body)
            self.assertIn(b"WAVE", body)
            return httpx.Response(200, json={"text": "Open the clock"})

        async with httpx.AsyncClient(transport=httpx.MockTransport(recognize)) as client:
            with patch("freefall.audio.stt.client", return_value=client):
                stt = OpenAITranscription("gpt-4o-mini-transcribe", "test-key", "https://example.invalid/v1", language="en")
                self.assertEqual(await stt.transcribe(b"\x00" * 4800, 24000), "Open the clock")

    def test_embedded_bridge_starts_with_english_and_preserves_explicit_override(self):
        seen = []

        async def fake_serve(host, port, cfg):
            seen.append((host, port, cfg.stt, cfg.stt_language))

        with patch.dict(os.environ), patch("freefall.server.serve", fake_serve):
            os.environ.pop("FREEFALL_STT_LANGUAGE", None)
            # _run uses the brain thread's event loop. Execute on a worker as in the APK.
            from concurrent.futures import ThreadPoolExecutor

            with ThreadPoolExecutor() as exe:
                options = {"provider": "fake:demo", "decider": "local", "stt": "fake:hello"}
                exe.submit(freefall_android._run, options).result()
                exe.submit(freefall_android._run, {**options, "stt_language": "en-GB"}).result()
                with patch.dict(os.environ, {"FREEFALL_STT_LANGUAGE": "auto"}):
                    exe.submit(freefall_android._run, options).result()

        self.assertEqual(seen, [
            ("127.0.0.1", 8765, "fake:hello", "en"),
            ("127.0.0.1", 8765, "fake:hello", "en"),
            ("127.0.0.1", 8765, "fake:hello", ""),
        ])

    def test_android_planner_and_guide_prompt_use_english(self):
        for guide in (False, True):
            prompt = system_prompt(platform="android", language="en", guide=guide)
            self.assertIn("in English", prompt)
            self.assertNotRegex(prompt, r"[\u4e00-\u9fff]")
        self.assertIn("The speaker uses English.", GeminiTranscription("test", None, "", "en").prompt)

    def test_embedded_native_and_websocket_dependencies_import(self):
        self.assertEqual(Image.new("RGB", (2, 2)).size, (2, 2))
        for module in ("websockets.asyncio.server", "freefall.server", "freefall.cli"):
            self.assertIsNotNone(import_module(module))


if __name__ == "__main__":
    unittest.main()
