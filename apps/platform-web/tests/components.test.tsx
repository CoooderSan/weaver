import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { EmptyState, ErrorState, LoadingState } from '../src/components/States';
import { StatusBadge } from '../src/components/StatusBadge';

describe('shared UI states', () => {
  it('renders semantic loading, error, empty, and run status states', () => {
    expect(renderToStaticMarkup(<LoadingState />)).toContain('role="status"');
    expect(renderToStaticMarkup(<ErrorState error={new Error('Runtime offline')} />)).toContain('Runtime offline');
    expect(renderToStaticMarkup(<EmptyState description="No runs" eyebrow="Empty" title="Nothing here" />)).toContain('Nothing here');
    expect(renderToStaticMarkup(<StatusBadge status="running" />)).toContain('status--running');
  });
});
