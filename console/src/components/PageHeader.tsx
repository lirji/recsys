import type { ReactNode } from 'react';

export default function PageHeader({
  title,
  description,
  extra,
  accent,
}: {
  title: ReactNode;
  description?: ReactNode;
  extra?: ReactNode;
  accent?: string;
}) {
  return (
    <div className="page-head">
      <div>
        <h1 style={{ borderInlineStartColor: accent }}>{title}</h1>
        {description && <div className="page-head-description">{description}</div>}
      </div>
      {extra && <div className="page-head-actions">{extra}</div>}
    </div>
  );
}
