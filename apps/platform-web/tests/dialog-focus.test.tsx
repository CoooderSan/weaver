// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState } from 'react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Dialog } from '../src/components/Dialog';
import { AppShell } from '../src/components/AppShell';
import { I18nProvider, useI18n } from '../src/i18n';

beforeEach(() => {
  localStorage.clear();
  vi.spyOn(navigator, 'language', 'get').mockReturnValue('en');
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

function DialogLocaleFixture(): JSX.Element {
  const [open, setOpen] = useState(false);
  const { t } = useI18n();
  return <><button onClick={() => setOpen(true)}>{t('New template')}</button>{open ? <Dialog title={t('New template')} onClose={() => setOpen(false)}>
    <label>{t('Name')}<input /></label><button>{t('Save draft')}</button>
  </Dialog> : null}</>;
}

describe('Dialog inherits the single AppShell language preference', () => {
  it('opens in either global locale without a duplicate selector and preserves keyboard boundaries', async () => {
    render(<I18nProvider><MemoryRouter><Routes><Route element={<AppShell />}><Route path="/" element={<DialogLocaleFixture />} /></Route></Routes></MemoryRouter></I18nProvider>);
    for (const [locale, title, name, save, close] of [
      ['en', 'New template', 'Name', 'Save draft', 'Close dialog'],
      ['zh-CN', '新建模板', '名称', '保存草稿', '关闭对话框'],
    ] as const) {
      await userEvent.selectOptions(screen.getByTestId('language-select'), locale);
      const opener = screen.getByRole('button', { name: title });
      await userEvent.click(opener);
      const dialog = screen.getByRole('dialog', { name: title });
      expect(screen.getAllByTestId('language-select')).toHaveLength(1);
      expect(within(dialog).queryByTestId('language-select')).toBeNull();
      expect(dialog.querySelector('.dialog__language')).toBeNull();
      expect(document.documentElement.lang).toBe(locale);
      expect(document.activeElement).toBe(within(dialog).getByLabelText(name));
      await userEvent.type(within(dialog).getByLabelText(name), 'Original 中文');
      within(dialog).getByRole('button', { name: save }).focus();
      await userEvent.tab();
      expect(document.activeElement).toBe(within(dialog).getByRole('button', { name: close }));
      await userEvent.tab({ shift: true });
      expect(document.activeElement).toBe(within(dialog).getByRole('button', { name: save }));
      expect(within(dialog).getByLabelText(name)).toHaveProperty('value', 'Original 中文');
      await userEvent.keyboard('{Escape}');
      expect(screen.queryByRole('dialog')).toBeNull();
      expect(document.activeElement).toBe(opener);
    }
  });
});

describe('Dialog focus recovery after asynchronous control changes', () => {
  it('recovers body focus on Tab and Shift+Tab after a submit control loses focus', () => {
    render(<I18nProvider><Dialog title="Retry command" onClose={vi.fn()}>
      <fieldset disabled><input aria-label="Frozen input" /></fieldset>
      <button type="submit">Retry submission</button>
    </Dialog></I18nProvider>);
    const retry = screen.getByRole('button', { name: 'Retry submission' });
    const close = screen.getByRole('button', { name: 'Close dialog' });
    retry.focus(); retry.blur();
    expect(document.activeElement).toBe(document.body);
    expect(fireEvent.keyDown(document.body, { key: 'Tab' })).toBe(false);
    expect(document.activeElement).toBe(close);
    close.blur();
    expect(document.activeElement).toBe(document.body);
    expect(fireEvent.keyDown(document.body, { key: 'Tab', shiftKey: true })).toBe(false);
    expect(document.activeElement).toBe(retry);
  });

  it('leaves native Tab navigation from an in-dialog summary intact', () => {
    render(<I18nProvider><Dialog title="Inspect" onClose={vi.fn()}>
      <details><summary>Technical details</summary><p>Recorded failure</p></details>
      <button>Retry</button>
    </Dialog></I18nProvider>);
    const summary = screen.getByText('Technical details');
    summary.focus();
    expect(document.activeElement).toBe(summary);
    expect(fireEvent.keyDown(summary, { key: 'Tab' })).toBe(true);
    expect(fireEvent.keyDown(summary, { key: 'Tab', shiftKey: true })).toBe(true);
  });

  it('keeps focus on the dialog root when no enabled controls remain', () => {
    render(<I18nProvider><Dialog title="Pending" onClose={vi.fn()}><p>Waiting</p></Dialog></I18nProvider>);
    const dialog = screen.getByRole('dialog');
    for (const control of dialog.querySelectorAll<HTMLButtonElement | HTMLSelectElement>('button,select')) control.disabled = true;
    (document.activeElement as HTMLElement).blur();
    expect(fireEvent.keyDown(document.body, { key: 'Tab' })).toBe(false);
    expect(document.activeElement).toBe(dialog);
    expect(fireEvent.keyDown(dialog, { key: 'Tab', shiftKey: true })).toBe(false);
    expect(document.activeElement).toBe(dialog);
  });
});
