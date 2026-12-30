import { features } from '../../config/features';
import ExperimentContext from './ExperimentContext';
import type { ReactNode } from 'react';
import { Alert, Segmented } from 'antd';
import { useSearchParams } from 'react-router-dom';
import type { AbReportData } from './abReport';
import CupedPanel from './CupedPanel';

export default function ReportBasis({
  report,
  file,
  children,
}: {
  report: Pick<AbReportData, 'cuped' | 'rows' | 'evidence'>;
  file: string;
  children: ReactNode;
}) {
  const [params, setParams] = useSearchParams();
  const adjusted = params.get('mode') === 'cuped';
  const choose = (value: string) => {
    const next = new URLSearchParams(params);
    next.set('file', file);
    for (const key of ['view', 'sort', 'sig', 'mode']) next.delete(key);
    if (value === 'cuped') next.set('mode', 'cuped');
    setParams(next, { replace: true });
  };
  return (
    <div className="obs-page">
      {features.experimentHistory && <ExperimentContext key={file} file={file} />}
      {report.evidence && (
        <Alert
          type={report.evidence.warning ? 'warning' : 'info'}
          showIcon
          message={report.evidence.text}
        />
      )}
      {(report.cuped || adjusted) && (
        <div className="catalog-links">
          <Segmented
            aria-label="统计口径"
            value={adjusted ? 'cuped' : 'raw'}
            options={[
              { label: '原始统计', value: 'raw' },
              { label: 'CUPED 调整', value: 'cuped' },
            ]}
            onChange={choose}
          />
          {!adjusted && !report.evidence && (
            <span className="action-note">当前查看原始曝光 CTR</span>
          )}
        </div>
      )}
      {adjusted ? <CupedPanel report={report.cuped} raw={report.rows} /> : children}
    </div>
  );
}
