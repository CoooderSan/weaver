import { useI18n } from '../i18n';
import { useEffect, useId, useRef, type ReactNode } from 'react';

/** Shared modal boundary: keyboard containment, Escape and invoking-focus restoration. */
export function Dialog({ children, title, eyebrow, onClose, className }: { readonly children: ReactNode; readonly title: string; readonly eyebrow?: string; readonly onClose: () => void; readonly className?: string }): JSX.Element {
  const { t } = useI18n();
  const titleId = useId();
  const dialog = useRef<HTMLDivElement>(null);
  const close = useRef(onClose);
  close.current = onClose;
  useEffect(() => {
    const previous = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const root = dialog.current;
    const focusable = (): HTMLElement[] => Array.from(root?.querySelectorAll<HTMLElement>('button:not(:disabled),input:not(:disabled),select:not(:disabled),textarea:not(:disabled),a[href],[tabindex="0"]') ?? []);
    (root?.querySelector<HTMLElement>('[data-initial-focus="true"]:not(:disabled)') ?? root?.querySelector<HTMLElement>('input:not(:disabled),select:not(:disabled),textarea:not(:disabled)') ?? focusable()[0] ?? root)?.focus();
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') { event.preventDefault(); close.current(); }
      if (event.key !== 'Tab') return;
      const targets = focusable();
      const first = targets[0]; const last = targets[targets.length - 1];
      // Disabling/removing the submitting control can leave focus on body without
      // a focusin event. Recover on the next Tab before native focus can escape.
      if (!first || !root?.contains(document.activeElement) || document.activeElement === root) {
        event.preventDefault(); (event.shiftKey ? last ?? root : first ?? root)?.focus();
      }
      else if (event.shiftKey && document.activeElement === first) { event.preventDefault(); (last ?? root)?.focus(); }
      else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); (first ?? root)?.focus(); }
    };
    const containFocus = (event: FocusEvent): void => { if (event.target instanceof Node && !root?.contains(event.target)) (focusable()[0] ?? root)?.focus(); };
    document.addEventListener('keydown', onKey);
    document.addEventListener('focusin', containFocus);
    const overflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    return () => {
      document.removeEventListener('keydown', onKey);
      document.removeEventListener('focusin', containFocus);
      document.body.style.overflow = overflow;
      previous?.focus();
    };
  }, []);
  return <div className="dialog-backdrop" onMouseDown={(event) => { if (event.target === event.currentTarget) onClose(); }}><div ref={dialog} tabIndex={-1} role="dialog" aria-modal="true" aria-labelledby={titleId} className={className ? `dialog ${className}` : 'dialog'}><div className="dialog__header"><div>{eyebrow ? <span className="eyebrow">{eyebrow}</span> : null}<h2 id={titleId}>{title}</h2></div><button aria-label={t("Close dialog")} className="icon-button" type="button" onClick={onClose}>×</button></div>{children}</div></div>;
}
