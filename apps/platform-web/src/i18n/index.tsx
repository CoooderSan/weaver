import { createContext, useContext, useEffect, useState, type ReactNode } from 'react';
import { messages, type MessageKey } from './catalog';

export type Locale = keyof typeof messages;
export const localeStorageKey = 'weaver.platform.locale';
export type Translate = (key: MessageKey, values?: Readonly<Record<string, string | number>>) => string;

export function translate(locale: Locale, key: MessageKey, values: Readonly<Record<string, string | number>> = {}): string {
  return messages[locale][key].replace(/\{(\w+)\}/g, (match, name: string) => String(values[name] ?? match));
}

export function initialLocale(): Locale {
  try { const saved = window.localStorage.getItem(localeStorageKey); if (saved === 'en' || saved === 'zh-CN') return saved; } catch { /* Storage may be blocked. */ }
  return typeof navigator !== 'undefined' && /^zh(?:-|$)/i.test(navigator.language) ? 'zh-CN' : 'en';
}

export function localeDate(locale: Locale, value: string): string {
  const date = new Date(value);
  return Number.isNaN(date.valueOf()) ? value : new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'medium' }).format(date);
}

/** Translate only known product errors; arbitrary server details remain separate raw data. */
export function localizeError(locale: Locale, value: string): string | undefined {
  if (Object.hasOwn(messages.en, value)) return translate(locale, value as MessageKey);
  const match = /^(.*?) (is required\.|must be valid JSON\.|must be a JSON object\.)$/.exec(value);
  if (!match) return undefined;
  const field = match[1] ?? '';
  return translate(locale, `{field} ${match[2]}` as MessageKey, { field: Object.hasOwn(messages.en, field) ? translate(locale, field as MessageKey) : field });
}

const defaultLocale: Locale = 'en';
const I18nContext = createContext({ locale: defaultLocale as Locale, setLocale: (_locale: Locale): void => {}, t: ((key, values) => translate('en', key, values)) as Translate, formatDate: (value: string) => localeDate('en', value) });

export function I18nProvider({ children }: { readonly children: ReactNode }): JSX.Element {
  const [locale, updateLocale] = useState<Locale>(initialLocale);
  useEffect(() => { document.documentElement.lang = locale; }, [locale]);
  const setLocale = (next: Locale): void => { updateLocale(next); try { window.localStorage.setItem(localeStorageKey, next); } catch { /* Keep in-memory choice when storage is denied. */ } };
  return <I18nContext.Provider value={{ locale, setLocale, t: (key, values) => translate(locale, key, values), formatDate: (value) => localeDate(locale, value) }}>{children}</I18nContext.Provider>;
}

export function useI18n(): React.ContextType<typeof I18nContext> { return useContext(I18nContext); }

export function LanguageSelect(): JSX.Element {
  const { locale, setLocale, t } = useI18n();
  return <label className="language-select"><span>{t('Language')}</span><select aria-label={t('Language')} data-testid="language-select" value={locale} onChange={(event) => { if (event.target.value === 'en' || event.target.value === 'zh-CN') setLocale(event.target.value); }}><option value="en">English</option><option value="zh-CN">简体中文</option></select></label>;
}
