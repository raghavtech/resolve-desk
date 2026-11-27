package com.resolvedesk.web;

import com.resolvedesk.auth.CurrentUser;
import com.resolvedesk.call.CallService;
import com.resolvedesk.call.CallSession;
import com.resolvedesk.org.Person;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * Call IT. A caller only ever reaches their own calls; staff can also list recent ones. Step 1 of the design carries
 * the caller's words as text; the voice service will send the same requests from speech.
 */
@RestController
@RequestMapping("/api/calls")
public class CallController {
    private final CallService calls;
    private final com.resolvedesk.call.VoiceClient voice;
    private final com.resolvedesk.config.SettingsService settings;

    public CallController(CallService calls, com.resolvedesk.call.VoiceClient voice, com.resolvedesk.config.SettingsService settings) {
        this.calls = calls;
        this.voice = voice;
        this.settings = settings;
    }

    /** Whether calls can be spoken: voice is on and the local voice service answers. */
    @GetMapping("/voice")
    public java.util.Map<String, Boolean> voice() {
        return java.util.Map.of("available", voice.available());
    }

    public record Heard(String heard, long millis, CallSession call) {}

    /** The built-in script lines and the fixed disclosure, for the Voice assistant page. */
    @GetMapping("/script")
    public java.util.Map<String, Object> script() {
        if (!CurrentUser.get().staff()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only support staff can see the script.");
        }
        return java.util.Map.of("defaults", CallService.DEFAULT_LINES);
    }

    /** The installed voices, for Settings. */
    @GetMapping("/voices")
    public List<com.resolvedesk.call.VoiceClient.Voice> voices() {
        return voice.voices();
    }

    /** A sample of one voice, so an admin can hear it before choosing it. */
    @GetMapping("/voices/sample")
    public org.springframework.http.ResponseEntity<byte[]> sample(@org.springframework.web.bind.annotation.RequestParam("voice") String name,
                                                                  @org.springframework.web.bind.annotation.RequestParam(defaultValue = "1.0") double speed) {
        if (!CurrentUser.get().staff()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only support staff can preview voices.");
        }
        return wav(voice.speak("Hi, you've reached the Acme IT Service Desk. I'm the AI assistant. What can I help you with today?",
                name, Math.max(0.7, Math.min(1.4, speed))));
    }

    /** How many parts (sentences, roughly) an AI turn is spoken in. */
    @GetMapping("/{id}/turns/{n}/parts")
    public java.util.Map<String, Integer> parts(@PathVariable String id, @PathVariable int n) {
        return java.util.Map.of("parts", com.resolvedesk.call.VoiceClient.parts(aiTurn(id, n)).size());
    }

    private String aiTurn(String id, int n) {
        CallSession c = calls.get(id, CurrentUser.get());
        if (n < 0 || n >= c.turns.size() || c.turns.get(n).speaker() != CallSession.Speaker.AI) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No such turn.");
        }
        return c.turns.get(n).text();
    }

    private static org.springframework.http.ResponseEntity<byte[]> wav(byte[] audio) {
        return org.springframework.http.ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.parseMediaType("audio/wav"))
                .header("Cache-Control", "private, no-store")
                .body(audio);
    }

    /** What the caller said, as recorded audio. It's transcribed locally and then handled like typed words. */
    @PostMapping(value = "/{id}/audio")
    public Heard audio(@PathVariable String id, @RequestBody byte[] audio,
                       @org.springframework.web.bind.annotation.RequestHeader(value = "Content-Type", required = false) String type) {
        Person me = CurrentUser.get();
        CallSession c = calls.get(id, me);
        if (audio.length == 0 || audio.length > 5 * 1024 * 1024) {
            throw new IllegalArgumentException("No audio, or more than 5 MB.");
        }
        var heard = voice.transcribe(audio, type);
        if (heard.text().isBlank() || heard.text().matches("(?i)[\\s.,!?]*(thanks for watching)?[\\s.,!?]*")) {
            // Silence or noise: say nothing back, or the assistant would talk over room noise.
            return new Heard("", heard.millis(), c);
        }
        if (heard.unclear(settings.get().phone.minConfidence)) {
            return new Heard("", heard.millis(), calls.notCaught(id, me));
        }
        return new Heard(heard.text(), heard.millis(), calls.say(id, me, heard.text()));
    }

    /** One of the AI's turns, spoken. Only the caller (or staff) can fetch it. */
    @GetMapping("/{id}/turns/{n}/speech")
    public org.springframework.http.ResponseEntity<byte[]> speech(@PathVariable String id, @PathVariable int n,
                                                                  @org.springframework.web.bind.annotation.RequestParam(required = false) Integer part) {
        String text = aiTurn(id, n);
        if (part != null) {
            List<String> parts = com.resolvedesk.call.VoiceClient.parts(text);
            if (part < 0 || part >= parts.size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No such part.");
            }
            text = parts.get(part);
        }
        return wav(voice.speak(text));
    }

    /** @param phone true simulates a phone line, where the caller gives an employee ID and PIN */
    public record Start(boolean phone) {}

    public record Say(String text) {}

    public record Keypad(String digits) {}

    @PostMapping
    public CallSession start(@RequestBody(required = false) Start req) {
        return calls.start(CurrentUser.get(), req != null && req.phone());
    }

    /** Interaction records, for staff. With {@code ticket}, the calls that opened that incident. */
    @GetMapping
    public List<CallSession> recent(@org.springframework.web.bind.annotation.RequestParam(required = false) String ticket) {
        Person me = CurrentUser.get();
        if (!me.staff()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only support staff can list calls.");
        }
        return calls.recent(200, ticket);
    }

    /** The incidents opened on a call, as they stand now. */
    @GetMapping("/{id}/related")
    public List<CallService.Related> related(@PathVariable String id) {
        return calls.related(calls.get(id, CurrentUser.get()));
    }

    /** For staff: a short summary of the call, with its incidents' current status. */
    @PostMapping("/{id}/summary")
    public CallService.Summary summarize(@PathVariable String id) {
        Person me = CurrentUser.get();
        if (!me.staff()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only support staff can summarise calls.");
        }
        return calls.summarize(id, me);
    }

    @GetMapping("/{id}")
    public CallSession get(@PathVariable String id) {
        return calls.get(id, CurrentUser.get());
    }

    @PostMapping("/{id}/say")
    public CallSession say(@PathVariable String id, @RequestBody Say req) {
        return calls.say(id, CurrentUser.get(), req.text());
    }

    @PostMapping("/{id}/keypad")
    public CallSession keypad(@PathVariable String id, @RequestBody Keypad req) {
        return calls.keypad(id, CurrentUser.get(), req.digits());
    }

    @PostMapping("/{id}/hangup")
    public CallSession hangUp(@PathVariable String id) {
        return calls.hangUp(id, CurrentUser.get());
    }
}
