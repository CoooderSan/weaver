import { LanguageSelect, useI18n } from '../i18n';
import type { MessageKey } from '../i18n/catalog';
import { NavLink, Outlet } from 'react-router-dom';
import weaverMark from '../assets/weaver-mark.svg';
import { Icon, type IconName } from './Icons';
import { NetworkStatus } from './NetworkStatus';

const nav: readonly { readonly to: string; readonly label: MessageKey; readonly icon: IconName }[] = [
  { to: '/templates', label: 'Templates', icon: 'agents' },
  { to: '/agents', label: 'Agents', icon: 'agents' },
  { to: '/deployments', label: 'Deployments', icon: 'deployments' },
  { to: '/invokers', label: 'Call keys', icon: 'activity' },
  { to: '/runtimes', label: 'Runtimes', icon: 'runtimes' },
  { to: '/conversations', label: 'Conversations', icon: 'runs' },
  { to: '/runs', label: 'Runs', icon: 'runs' },
];

export function AppShell(): JSX.Element {
  const { t } = useI18n();
  return (
    <div className="app-shell">
      <aside className="sidebar">
        <NavLink aria-label={t("Weaver home")} className="brand" to="/runs">
          <img alt="" className="brand__mark" height={34} src={weaverMark} width={34} />
          <span><strong>Weaver</strong><small>{t("Agent Platform")}</small></span>
        </NavLink>
        <nav aria-label={t("Primary navigation")} className="sidebar__nav">
          <span className="sidebar__label">{t("BUILD & OPERATE")}</span>
          {nav.map((item) => (
            <NavLink
              aria-label={t(item.label)}
              className={({ isActive }) => `nav-item${isActive ? ' nav-item--active' : ''}`}
              key={item.to}
              to={item.to}
            >
              <Icon name={item.icon} />
              <span>{t(item.label)}</span>
            </NavLink>
          ))}
        </nav>
        <div className="sidebar__foot">
          <span><strong>{t("Local workspace")}</strong><small>{t("Development")}</small></span>
        </div>
      </aside>
      <div className="workspace">
        <header className="topbar">
          <span className="workspace-label">{t("Weaver / Agent workspace")}</span>
          <div className="topbar__right"><span className="muted-copy">{t("Platform API v1 · Local development")}</span><LanguageSelect /></div>
        </header>
        <main className="main-content"><NetworkStatus /><Outlet /></main>
      </div>
    </div>
  );
}
