"""ResolveDesk voice service: local speech-to-text and text-to-speech for Call IT.

Runs on 127.0.0.1 only; ResolveDesk calls it and passes audio through, so the browser never talks to it directly.
Audio is processed in memory and never written to disk.

  POST /stt     body: recorded audio (webm, ogg, wav...)  -> {"text": "...", "millis": 412}
  POST /tts     body: {"text": "...", "voice": "af_heart", "speed": 1.0}  -> audio/wav
  GET  /voices                                            -> the voices installed, with accent and gender
  GET  /health                                            -> {"ok": true, ...}

Two speech engines: Kokoro (natural, US and UK voices, about 0.5 s a sentence) and Piper (faster, more synthetic).
"""
import io
import json
import os
import shutil
import subprocess
import sys
import time
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Lock

import numpy as np
from faster_whisper import WhisperModel
from piper import PiperVoice

try:
    from kokoro_onnx import Kokoro
except ImportError:  # Kokoro is optional; Piper always works
    Kokoro = None

HERE = os.path.dirname(os.path.abspath(__file__))
PORT = int(os.environ.get("VOICE_PORT", "8485"))
WHISPER = os.environ.get("WHISPER_MODEL", "small.en")
# Apple GPU first: about 0.5 s for a sentence with small.en on an M3 Pro, against 1.2 s on the CPU.
DEVICE = os.environ.get("WHISPER_DEVICE", "mps")
VOICE = os.environ.get("PIPER_VOICE", os.path.join(HERE, "models", "en_US-lessac-medium.onnx"))
KOKORO_MODEL = os.path.join(HERE, "models", "kokoro", "kokoro-v1.0.onnx")
KOKORO_VOICES = os.path.join(HERE, "models", "kokoro", "voices-v1.0.bin")
DEFAULT_VOICE = os.environ.get("DEFAULT_VOICE", "af_heart")

# The English voices offered to admins. Kokoro names start with a (American) or b (British), then f or m.
CATALOGUE = {
    "af_heart": ("Heart", "US", "female"), "af_bella": ("Bella", "US", "female"), "af_nicole": ("Nicole", "US", "female"),
    "af_sarah": ("Sarah", "US", "female"), "af_sky": ("Sky", "US", "female"),
    "am_michael": ("Michael", "US", "male"), "am_adam": ("Adam", "US", "male"), "am_eric": ("Eric", "US", "male"),
    "bf_emma": ("Emma", "UK", "female"), "bf_isabella": ("Isabella", "UK", "female"), "bf_alice": ("Alice", "UK", "female"),
    "bf_lily": ("Lily", "UK", "female"),
    "bm_george": ("George", "UK", "male"), "bm_lewis": ("Lewis", "UK", "male"), "bm_daniel": ("Daniel", "UK", "male"),
    "piper_lessac": ("Lessac (fast, more synthetic)", "US", "female"),
}
MAX_AUDIO = 10 * 1024 * 1024
MAX_TEXT = 2000
# Words a general model mishears on IT calls. Whisper uses this as context, not as a fixed list.
VOCABULARY = ("IT service desk call. GlobalProtect, AnyConnect, VPN, Okta, Okta Verify, MFA, Outlook, Teams, Workday, "
              "PaperCut, Wi-Fi, OneDrive, SharePoint, laptop, password reset, locked out, employee ID E2011.")

print(f"Loading Whisper {WHISPER} and the Piper voice...", flush=True)
try:
    stt = WhisperModel(WHISPER, device=DEVICE, compute_type="float16" if DEVICE == "mps" else "int8",
                       download_root=os.path.join(HERE, "models", "whisper"))
except Exception as e:  # the Metal backend is experimental in CTranslate2
    print(f"{DEVICE} unavailable ({e}); using the CPU", flush=True)
    DEVICE = "cpu"
    stt = WhisperModel(WHISPER, device="cpu", compute_type="int8", download_root=os.path.join(HERE, "models", "whisper"))
piper = PiperVoice.load(VOICE)
kokoro = None
if Kokoro is not None and os.path.exists(KOKORO_MODEL) and os.path.exists(KOKORO_VOICES):
    kokoro = Kokoro(KOKORO_MODEL, KOKORO_VOICES)
else:
    print("Kokoro isn't installed; only the Piper voice is available", flush=True)
stt_lock, tts_lock = Lock(), Lock()


def installed():
    return [v for v in CATALOGUE if (v.startswith("piper_") or kokoro is not None)]


FFMPEG = shutil.which("ffmpeg") or "/opt/homebrew/bin/ffmpeg"


def decode(audio: bytes) -> np.ndarray:
    """Any container the browser records (webm/opus, ogg, wav) to 16 kHz mono float samples, in memory."""
    out = subprocess.run([FFMPEG, "-nostdin", "-loglevel", "error", "-i", "pipe:0", "-f", "f32le", "-ac", "1",
                          "-ar", "16000", "pipe:1"], input=audio, capture_output=True, check=True, timeout=30)
    return np.frombuffer(out.stdout, dtype=np.float32)


def transcribe(audio: bytes):
    """The words, and how sure Whisper is of them: the average log probability per token, about -0.2 when clear."""
    samples = decode(audio)
    with stt_lock:
        segments, _ = stt.transcribe(samples, language="en", beam_size=1, vad_filter=True,
                                     initial_prompt=VOCABULARY, condition_on_previous_text=False)
        segments = list(segments)
    text = " ".join(s.text.strip() for s in segments).strip()
    if not segments:
        return text, None, 1.0
    weight = sum(max(1, s.end - s.start) for s in segments)
    logprob = sum(s.avg_logprob * max(1, s.end - s.start) for s in segments) / weight
    no_speech = max(s.no_speech_prob for s in segments)
    return text, round(logprob, 3), round(no_speech, 3)


def speak(text: str, voice: str = DEFAULT_VOICE, speed: float = 1.0) -> bytes:
    if voice not in installed():
        voice = DEFAULT_VOICE if DEFAULT_VOICE in installed() else "piper_lessac"
    buf = io.BytesIO()
    with tts_lock, wave.open(buf, "wb") as wf:
        if voice.startswith("piper_"):
            piper.synthesize_wav(text, wf)
        else:
            samples, rate = kokoro.create(text, voice=voice, speed=max(0.7, min(1.4, speed)),
                                          lang="en-gb" if voice.startswith("b") else "en-us")
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(rate)
            wf.writeframes((np.clip(samples, -1, 1) * 32767).astype(np.int16).tobytes())
    return buf.getvalue()


# Warm both models so the first caller doesn't wait for them.
speak("Ready.", "piper_lessac")
if kokoro is not None:
    speak("Ready.", DEFAULT_VOICE)
transcribe(speak("Hello, I can't connect to the VPN.", "piper_lessac"))
print(f"Voice service ready on 127.0.0.1:{PORT}", flush=True)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):  # one line per request, without the audio
        sys.stdout.write("%s %s\n" % (self.command, self.path))

    def _json(self, code, body):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _body(self, limit):
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0 or length > limit:
            return None
        return self.rfile.read(length)

    def do_GET(self):
        if self.path == "/health":
            self._json(200, {"ok": True, "stt": WHISPER, "device": DEVICE, "kokoro": kokoro is not None,
                             "defaultVoice": DEFAULT_VOICE})
        elif self.path == "/voices":
            self._json(200, [{"id": v, "name": CATALOGUE[v][0], "accent": CATALOGUE[v][1], "gender": CATALOGUE[v][2]}
                             for v in installed()])
        else:
            self._json(404, {"error": "not found"})

    def do_POST(self):
        started = time.time()
        if self.path == "/stt":
            audio = self._body(MAX_AUDIO)
            if audio is None:
                return self._json(400, {"error": "No audio, or more than 10 MB."})
            try:
                text, logprob, no_speech = transcribe(audio)
            except Exception as e:  # undecodable audio
                return self._json(400, {"error": f"Couldn't read the audio: {e.__class__.__name__}"})
            return self._json(200, {"text": text, "logprob": logprob, "noSpeech": no_speech,
                                    "millis": int((time.time() - started) * 1000)})
        if self.path == "/tts":
            raw = self._body(64 * 1024)
            try:
                req = json.loads(raw or b"{}")
                text = (req.get("text") or "").strip()[:MAX_TEXT]
                voice = str(req.get("voice") or DEFAULT_VOICE)
                speed = float(req.get("speed") or 1.0)
            except (ValueError, TypeError):
                text, voice, speed = "", DEFAULT_VOICE, 1.0
            if not text:
                return self._json(400, {"error": "No text."})
            wav = speak(text, voice, speed)
            self.send_response(200)
            self.send_header("Content-Type", "audio/wav")
            self.send_header("Content-Length", str(len(wav)))
            self.send_header("X-Millis", str(int((time.time() - started) * 1000)))
            self.end_headers()
            self.wfile.write(wav)
            return
        self._json(404, {"error": "not found"})


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
