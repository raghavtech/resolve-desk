import { Component, computed, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, AuthStore, NetworkAccount, PinStatus, avatarUrl, errorMessage } from './api';

/** The signed-in person's simulated network account. */
@Component({
  selector: 'app-account-page',
  imports: [DatePipe, RouterLink],
  styles: [`
    .acct { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
    .profile { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 12px 24px; margin: 8px 0 0; }
    .profile dt { font-size: 12px; color: var(--muted); }
    .profile dd { margin: 2px 0 0; font-size: 15px; }
    .profile .id { font: 600 18px var(--mono); letter-spacing: 0.04em; }
    .who-card { display: flex; gap: 20px; align-items: center; margin: 8px 0 4px; flex-wrap: wrap; }
    .photo { width: 96px; height: 96px; border-radius: 50%; object-fit: cover; flex: none; border: 1px solid var(--line); }
    .photo.initials { display: inline-flex; align-items: center; justify-content: center; background: var(--surface-2);
      color: var(--muted); font-size: 32px; font-weight: 650; }
  `],
  template: `
    <div class="page">
      <h1>My account</h1>
      <p class="muted lead">Your profile, your Acme network account (laptop and email sign-in), and your phone PIN for calling IT. The account is simulated for the demo.</p>
      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      @if (auth.person(); as me) {
        <section class="card">
          <h2>Profile</h2>
          <div class="who-card">
            @if (photo(); as src) {
              <img class="photo" [src]="src" alt="Your profile photo" />
            } @else {
              <span class="photo initials" aria-hidden="true">{{ initials() }}</span>
            }
            <div>
              <div class="row">
                <button type="button" class="btn" [disabled]="uploading()" (click)="picker.click()">
                  {{ uploading() ? 'Uploading…' : photo() ? 'Change photo' : 'Upload photo' }}</button>
                @if (photo()) {
                  <button type="button" class="btn danger" [disabled]="uploading()" (click)="removePhoto()">Remove</button>
                }
              </div>
              <p class="muted small" style="margin: 6px 0 0">A PNG or JPEG. It's cropped to a square, and location and other details stored in the photo are removed.</p>
              @if (photoError(); as e) { <p class="small err" style="margin: 4px 0 0">{{ e }}</p> }
              <input #picker type="file" accept="image/png,image/jpeg,image/webp,image/heic" hidden (change)="choose(picker)" />
            </div>
          </div>
          <dl class="profile">
            <div><dt>Employee ID</dt><dd class="id">{{ me.id }}</dd></div>
            <div><dt>Name</dt><dd>{{ me.name }}</dd></div>
            <div><dt>Job title</dt><dd>{{ me.title || '–' }}</dd></div>
            <div><dt>Department</dt><dd>{{ me.department || '–' }}</dd></div>
            <div><dt>Location</dt><dd>{{ me.location || '–' }}</dd></div>
            <div><dt>Email</dt><dd>{{ me.email }}</dd></div>
          </dl>
          <p class="muted small" style="margin: 12px 0 0">When you call IT on a phone line, you'll be asked for your employee ID.</p>
        </section>
      }

      <section class="card">
        <h2>Network account</h2>
        @if (account(); as a) {
          <div class="acct">
            <span><b>{{ auth.person()?.username }}</b> <span class="muted">· {{ auth.person()?.email }}</span></span>
            @if (a.locked) {
              <span class="tag warn">Locked after {{ a.failedAttempts }} failed sign-ins</span>
            } @else {
              <span class="tag ok">Active</span>
            }
            @if (a.passwordLastSet) {
              <span class="muted small">Password last set {{ a.passwordLastSet | date: 'medium' }}</span>
            }
          </div>
          @if (!a.locked) {
            <p class="muted small" style="margin-top: 10px">
              To try the AI specialist, lock your account, then
              <a routerLink="/tickets">file a ticket</a> saying you're locked out. Password reset links arrive in your
              <a routerLink="/inbox">inbox</a>.
            </p>
            <button type="button" class="btn" [disabled]="busy()" (click)="lockout()">Simulate 5 failed sign-ins</button>
          }
        }
      </section>

      <section class="card">
        <h2>Phone PIN</h2>
        <p class="muted small" style="margin-top: 4px">On a phone line, the service desk checks it's you with your employee ID
          ({{ auth.person()?.id }}) and this PIN, typed on the keypad. Nobody at IT will ever ask you to say it. You can only set or change it here, signed in.</p>
        @if (pin(); as p) {
          <p class="small">
            @if (p.lockedUntil) {
              <span class="tag warn">Locked until {{ p.lockedUntil | date: 'shortTime' }}</span> Too many wrong PINs on a call. Setting a new PIN clears the lock.
            } @else if (p.set) {
              <span class="tag ok">Set</span> <span class="muted">on {{ p.setAt | date: 'mediumDate' }}</span>
            } @else {
              <span class="tag plain">Not set</span> You'll need one to verify on a phone line.
            }
          </p>
        }
        <form class="row" (submit)="savePin($event)" autocomplete="off">
          <input #np type="password" inputmode="numeric" maxlength="6" placeholder="New PIN, 4 to 6 digits" aria-label="New PIN"
                 [value]="newPin()" (input)="newPin.set(np.value)" />
          <input #cp type="password" inputmode="numeric" maxlength="6" placeholder="Type it again" aria-label="Confirm PIN"
                 [value]="confirmPin()" (input)="confirmPin.set(cp.value)" />
          <button type="submit" class="btn primary" [disabled]="busy() || newPin().length < 4">{{ pin()?.set ? 'Change PIN' : 'Set PIN' }}</button>
        </form>
        @if (pinNote(); as n) { <p class="small" [class.err]="pinError()">{{ n }}</p> }
      </section>
    </div>
  `,
})
export class AccountPage {
  private readonly api = inject(Api);
  readonly auth = inject(AuthStore);
  readonly account = signal<NetworkAccount | null>(null);
  readonly busy = signal(false);
  readonly uploading = signal(false);
  readonly photoError = signal<string | null>(null);
  readonly photo = computed(() => {
    const me = this.auth.me();
    return me && me.avatar ? avatarUrl(me.person.id, me.avatar) : null;
  });
  readonly initials = computed(() => (this.auth.person()?.name ?? '').split(' ').map((w) => w[0]).slice(0, 2).join(''));

  /** Crops to a centred square and scales to 512 pixels in the browser, then uploads as JPEG. */
  async choose(input: HTMLInputElement) {
    const file = input.files?.[0];
    input.value = '';
    if (!file) return;
    this.photoError.set(null);
    if (file.size > 20 * 1024 * 1024) {
      this.photoError.set('That photo is larger than 20 MB.');
      return;
    }
    this.uploading.set(true);
    try {
      const bitmap = await createImageBitmap(file);
      const side = Math.min(bitmap.width, bitmap.height);
      const canvas = document.createElement('canvas');
      canvas.width = canvas.height = Math.min(512, side);
      canvas.getContext('2d')!.drawImage(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side, 0, 0, canvas.width, canvas.height);
      const blob = await new Promise<Blob>((done, fail) => canvas.toBlob((b) => (b ? done(b) : fail(new Error('Could not read the photo'))), 'image/jpeg', 0.9));
      const r = await this.api.uploadAvatar(blob);
      this.auth.me.update((m) => (m ? { ...m, avatar: r.avatar } : m));
    } catch (err) {
      this.photoError.set(err instanceof DOMException || err instanceof TypeError ? "That file isn't a photo this browser can read." : errorMessage(err));
    } finally {
      this.uploading.set(false);
    }
  }

  async removePhoto() {
    this.uploading.set(true);
    try {
      await this.api.removeAvatar();
      this.auth.me.update((m) => (m ? { ...m, avatar: null } : m));
    } catch (err) {
      this.photoError.set(errorMessage(err));
    } finally {
      this.uploading.set(false);
    }
  }
  readonly pin = signal<PinStatus | null>(null);
  readonly newPin = signal('');
  readonly confirmPin = signal('');
  readonly pinNote = signal<string | null>(null);
  readonly pinError = signal(false);
  readonly error = signal<string | null>(null);

  constructor() {
    this.api.myAccount().then((a) => this.account.set(a)).catch((err) => this.error.set(errorMessage(err)));
    this.api.pinStatus().then((p) => this.pin.set(p)).catch((err) => this.error.set(errorMessage(err)));
  }

  async savePin(e: Event) {
    e.preventDefault();
    if (this.newPin() !== this.confirmPin()) {
      this.pinError.set(true);
      this.pinNote.set("The two PINs don't match.");
      return;
    }
    this.busy.set(true);
    try {
      this.pin.set(await this.api.setPin(this.newPin()));
      this.pinError.set(false);
      this.pinNote.set('Your phone PIN is set.');
      this.newPin.set('');
      this.confirmPin.set('');
    } catch (err) {
      this.pinError.set(true);
      this.pinNote.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }

  async lockout() {
    this.busy.set(true);
    try {
      this.account.set(await this.api.simulateLockout());
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
