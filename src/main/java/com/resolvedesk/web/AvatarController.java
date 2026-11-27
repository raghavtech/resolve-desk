package com.resolvedesk.web;

import com.resolvedesk.org.AvatarStore;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Profile photos, for anyone signed in. Uploading is only for one's own photo, under /api/me/avatar. */
@RestController
public class AvatarController {
    private final AvatarStore avatars;

    public AvatarController(AvatarStore avatars) {
        this.avatars = avatars;
    }

    /** The URL carries the photo's version, so a browser may keep it until the version changes. */
    @GetMapping("/api/people/{id}/avatar")
    public ResponseEntity<byte[]> avatar(@PathVariable String id) {
        byte[] photo = avatars.read(id);
        if (photo == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No photo.");
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG)
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "private, max-age=86400")
                .body(photo);
    }
}
