import type { SVGProps } from 'react';

export type IconName =
  | 'agents'
  | 'deployments'
  | 'runtimes'
  | 'runs'
  | 'activity'
  | 'chevron'
  | 'external'
  | 'plus'
  | 'search'
  | 'stop';

const paths: Record<IconName, JSX.Element> = {
  activity: <><path d="M4 12h3l2-6 4 12 2-6h5" /></>,
  agents: <><circle cx="12" cy="8" r="3" /><path d="M6 19v-2a6 6 0 0 1 12 0v2M5 6l-2 2 2 2M19 6l2 2-2 2" /></>,
  chevron: <path d="m9 18 6-6-6-6" />,
  deployments: <><path d="m12 3 8 4.5-8 4.5-8-4.5L12 3Z" /><path d="m4 12 8 4.5 8-4.5M4 16.5l8 4.5 8-4.5" /></>,
  external: <><path d="M14 4h6v6M20 4l-9 9" /><path d="M18 13v6a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1h6" /></>,
  plus: <path d="M12 5v14M5 12h14" />,
  runtimes: <><rect x="3" y="4" width="18" height="6" rx="2" /><rect x="3" y="14" width="18" height="6" rx="2" /><path d="M7 7h.01M7 17h.01M11 7h6M11 17h6" /></>,
  runs: <><path d="M8 5v14l11-7-11-7Z" /></>,
  search: <><circle cx="11" cy="11" r="7" /><path d="m20 20-4-4" /></>,
  stop: <rect x="6" y="6" width="12" height="12" rx="2" />,
};

export function Icon({ name, ...props }: SVGProps<SVGSVGElement> & { readonly name: IconName }): JSX.Element {
  return (
    <svg aria-hidden="true" fill="none" height="18" viewBox="0 0 24 24" width="18" {...props}>
      <g stroke="currentColor" strokeLinecap="round" strokeLinejoin="round" strokeWidth="1.8">
        {paths[name]}
      </g>
    </svg>
  );
}
