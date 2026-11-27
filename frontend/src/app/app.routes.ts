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
import { AccountPage } from './account-page';
import { CallPage } from './call-page';
import { GroupPage } from './group-page';
import { PersonPage } from './person-page';
import { VoiceAssistantPage } from './voice-assistant-page';
import { InteractionsPage } from './interactions-page';
import { InteractionPage } from './interaction-page';
import { ResetPage } from './reset-page';
import { EvalPage } from './eval-page';
import { ChangesPage } from './changes-page';
import { PlaybooksPage } from './playbooks-page';
import { PrivacyPage } from './privacy-page';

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
  { path: 'login', component: LoginPage, title: 'Sign in · ResolveDesk' },
  { path: '', pathMatch: 'full', canActivate: [home], children: [] },
  { path: 'dashboard', component: DashboardPage, canActivate: [need('staff')], title: 'Dashboard · ResolveDesk' },
  { path: 'tickets', component: TicketsPage, canActivate: [need('any')], title: 'Tickets · ResolveDesk' },
  { path: 'tickets/:number', component: TicketPage, canActivate: [need('any')], title: 'Ticket · ResolveDesk' },
  { path: 'inbox', component: InboxPage, canActivate: [need('any')], title: 'Inbox · ResolveDesk' },
  { path: 'interactions', component: InteractionsPage, canActivate: [need('staff')], title: 'Interactions · ResolveDesk' },
  { path: 'interactions/:number', component: InteractionPage, canActivate: [need('staff')], title: 'Interaction · ResolveDesk' },
  { path: 'voice-assistant', component: VoiceAssistantPage, canActivate: [need('admin')], title: 'Voice assistant · ResolveDesk' },
  { path: 'call', component: CallPage, canActivate: [need('any')], title: 'Call IT · ResolveDesk' },
  { path: 'account', component: AccountPage, canActivate: [need('any')], title: 'My account · ResolveDesk' },
  { path: 'reset/:token', component: ResetPage, canActivate: [need('any')], title: 'Reset password · ResolveDesk' },
  { path: 'playbooks', component: PlaybooksPage, canActivate: [need('staff')], title: 'Playbooks · ResolveDesk' },
  { path: 'changes', component: ChangesPage, canActivate: [need('staff')], title: 'Changes · ResolveDesk' },
  { path: 'directory', component: DirectoryPage, canActivate: [need('staff')], title: 'Directory · ResolveDesk' },
  { path: 'directory/groups/:name', component: GroupPage, canActivate: [need('staff')], title: 'Group · ResolveDesk' },
  { path: 'directory/users/:id', component: PersonPage, canActivate: [need('staff')], title: 'User · ResolveDesk' },
  { path: 'kb', component: KnowledgePage, canActivate: [need('staff')], title: 'Knowledge base · ResolveDesk' },
  { path: 'kb/:number', component: ArticlePage, canActivate: [need('staff')], title: 'Article · ResolveDesk' },
  { path: 'search', component: SearchPage, canActivate: [need('admin')], title: 'Search · ResolveDesk' },
  { path: 'library', component: LibraryPage, canActivate: [need('admin')], title: 'Library · ResolveDesk' },
  { path: 'eval', component: EvalPage, canActivate: [need('admin')], title: 'Evaluation · ResolveDesk' },
  { path: 'privacy', component: PrivacyPage, canActivate: [need('admin')], title: 'Privacy · ResolveDesk' },
  { path: 'settings', component: SettingsPage, canActivate: [need('admin')], title: 'Settings · ResolveDesk' },
  { path: '**', redirectTo: '' },
];
