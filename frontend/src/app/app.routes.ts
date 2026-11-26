import { Routes } from '@angular/router';
import { SearchPage } from './search-page';
import { LibraryPage } from './library-page';
import { SettingsPage } from './settings-page';
import { TicketsPage } from './tickets-page';
import { TicketPage } from './ticket-page';
import { KnowledgePage } from './knowledge-page';
import { ArticlePage } from './article-page';

export const routes: Routes = [
  { path: '', component: SearchPage, title: 'Search · RAG Search' },
  { path: 'tickets', component: TicketsPage, title: 'Service desk · RAG Search' },
  { path: 'tickets/:number', component: TicketPage, title: 'Ticket · RAG Search' },
  { path: 'kb', component: KnowledgePage, title: 'Knowledge base · RAG Search' },
  { path: 'kb/:number', component: ArticlePage, title: 'Article · RAG Search' },
  { path: 'library', component: LibraryPage, title: 'Library · RAG Search' },
  { path: 'settings', component: SettingsPage, title: 'Settings · RAG Search' },
  { path: '**', redirectTo: '' },
];
