import { inject } from '@angular/core';
import { CanActivateFn, Router, Routes } from '@angular/router';
import { AuthStore } from './api';
import { SearchPage } from './search-page';
import { LibraryPage } from './library-page';
import { SettingsPage } from './settings-page';
import { TicketsPage } from './tickets-page';
import { TicketPage } from './ticket-page';
import { KnowledgePage } from './knowledge-page';
import { ArticlePage } from './article-page';
import { LoginPage } from './login-page';
import { DashboardPage } from './dashboard-page';
import { DirectoryPage } from './directory-page';
import { InboxPage } from './inbox-page';
import { ResetPage } from './reset-page';

/** Signed in, and with at least the given role; otherwise to sign-in or the person's home page. */
function need(level: 'any' | 'staff' | 'admin'): CanActivateFn {
  return async () => {
    const auth = inject(AuthStore);
    const router = inject(Router);
    const me = await auth.ensure();
    if (!me) return router.parseUrl('/login');
    if (level === 'staff' && !me.staff) return router.parseUrl('/tickets');
    if (level === 'admin' && !me.admin) return router.parseUrl(me.staff ? '/dashboard' : '/tickets');
    return true;
  };
}

/** Staff land on the dashboard, employees on their tickets. */
const home: CanActivateFn = async () => {
  const me = await inject(AuthStore).ensure();
  const router = inject(Router);
  return router.parseUrl(!me ? '/login' : me.staff ? '/dashboard' : '/tickets');
};

export const routes: Routes = [
  { path: 'login', component: LoginPage, title: 'Sign in · Acme Service Desk' },
  { path: '', pathMatch: 'full', canActivate: [home], children: [] },
  { path: 'dashboard', component: DashboardPage, canActivate: [need('staff')], title: 'Dashboard · Acme Service Desk' },
  { path: 'tickets', component: TicketsPage, canActivate: [need('any')], title: 'Tickets · Acme Service Desk' },
  { path: 'tickets/:number', component: TicketPage, canActivate: [need('any')], title: 'Ticket · Acme Service Desk' },
  { path: 'inbox', component: InboxPage, canActivate: [need('any')], title: 'My account · Acme Service Desk' },
  { path: 'reset/:token', component: ResetPage, canActivate: [need('any')], title: 'Reset password · Acme Service Desk' },
  { path: 'directory', component: DirectoryPage, canActivate: [need('staff')], title: 'Directory · Acme Service Desk' },
  { path: 'kb', component: KnowledgePage, canActivate: [need('staff')], title: 'Knowledge base · Acme Service Desk' },
  { path: 'kb/:number', component: ArticlePage, canActivate: [need('staff')], title: 'Article · Acme Service Desk' },
  { path: 'search', component: SearchPage, canActivate: [need('admin')], title: 'Search · RAG Search' },
  { path: 'library', component: LibraryPage, canActivate: [need('admin')], title: 'Library · RAG Search' },
  { path: 'settings', component: SettingsPage, canActivate: [need('admin')], title: 'Settings · RAG Search' },
  { path: '**', redirectTo: '' },
];
