package com.resolvedesk.auth;

import com.resolvedesk.org.Person;
import org.springframework.http.HttpStatus;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/** The signed-in person for the current request, set by {@link AuthFilter}. */
public final class CurrentUser {
    private CurrentUser() {}

    public static Person get() {
        var attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        Person p = attrs == null ? null : (Person) attrs.getRequest().getAttribute(AuthFilter.USER);
        if (p == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Please sign in.");
        }
        return p;
    }
}
