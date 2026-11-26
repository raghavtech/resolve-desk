import { ApplicationConfig, provideBrowserGlobalErrorListeners } from '@angular/core';
import { HttpErrorResponse, HttpInterceptorFn, provideHttpClient, withFetch, withInterceptors } from '@angular/common/http';
import { provideRouter, withComponentInputBinding, withHashLocation } from '@angular/router';
import { catchError, throwError } from 'rxjs';
import { routes } from './app.routes';

/** A 401 anywhere but the session check means the session ended, so go back to sign-in. */
const signInOn401: HttpInterceptorFn = (req, next) =>
  next(req).pipe(
    catchError((e) => {
      if (e instanceof HttpErrorResponse && e.status === 401 && !req.url.startsWith('/api/auth/')) {
        location.hash = '#/login';
      }
      return throwError(() => e);
    }),
  );

export const appConfig: ApplicationConfig = {
  providers: [
    provideBrowserGlobalErrorListeners(),
    provideHttpClient(withFetch(), withInterceptors([signInOn401])),
    // Hash URLs mean the server never needs a catch-all route back to index.html.
    provideRouter(routes, withHashLocation(), withComponentInputBinding()),
  ],
};
