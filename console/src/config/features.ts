/** 只接受逐项启用。构建开关决定入口，不能替代服务端的资源授权。 */
export function consoleFeatures(keys = '', build = '', rate = '') {
  const enabled = new Set(keys.split(',').map((key) => key.trim()));
  const has = (key: string) => enabled.has(key);
  const sampleRate = /^(0(\.\d+)?|1(\.0+)?)$/.test(rate) ? Number(rate) : 0;
  const buildId = /^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,47}$/.test(build) ? build : '';
  return {
    quality: has('data-quality'),
    tuning: has('tuning-history'),
    operations: has('operations'),
    operationWrites: has('operations') && has('operation-writes'),
    business: has('business'),
    businessWrites: has('business') && has('business-writes'),
    businessPreview: has('business') && has('business-preview'),
    personal: has('personal'),
    personalSessions: has('personal') && has('personal-sessions'),
    personalSearch: has('personal') && has('personal-search'),
    personalSuggestions: has('personal') && has('personal-search') && has('personal-suggestions'),
    personalImages: has('personal') && has('personal-search') && has('personal-images'),
    decisionExtensions: has('decision-extensions'),
    recallDecision: has('recall-decision'),
    registry: has('registry'),
    registryWrites: has('registry') && has('registry-writes'),
    readiness: has('readiness'),
    jobRuns: has('job-runs'),
    jobCommands: has('job-runs') && has('job-commands'),
    traces: has('traces'),
    traceAssistant: has('traces') && has('trace-assistant'),
    traceEvidence:
      has('traces') && has('trace-assistant') && has('series') && has('trace-evidence'),
    series: has('series'),
    vitals: has('vitals'),
    experienceRead: has('experience-read'),
    experienceSend: has('experience-send') && !!buildId && sampleRate > 0,
    sampleRate,
    buildId,
    incidents: has('incidents'),
    incidentActions: has('incidents') && has('incident-actions'),
    campaigns: has('pilot-campaigns'),
    campaignWrites: has('pilot-campaigns') && has('pilot-campaign-writes'),
    simulation: has('pilot-simulation'),
    simulationWrites: has('pilot-simulation') && has('pilot-simulation-writes'),
    conversions: has('pilot-conversions'),
    finance: has('pilot-finance'),
    financeWrites: has('pilot-finance') && has('pilot-finance-writes'),
    catalogCommands: has('catalog-commands'),
    catalogWrites: has('catalog-commands') && has('catalog-writes'),
    adReviews: has('ad-reviews'),
    dailyReports: has('daily-reports') && has('pilot-finance'),
    catalogPages: has('catalog-pages'),
    experimentHistory: has('experiment-history'),
    experimentVersions: has('experiment-versions'),
    experimentCommands: has('experiment-versions') && has('experiment-commands'),
  } as const;
}

export const features = consoleFeatures(
  import.meta.env.VITE_CONSOLE_FEATURES,
  import.meta.env.VITE_CONSOLE_BUILD,
  import.meta.env.VITE_EXPERIENCE_SAMPLE_RATE,
);

export const isolatedRecall =
  features.decisionExtensions ||
  features.recallDecision ||
  import.meta.env.VITE_DEBUG_DECISIONS_ENABLED === 'true';

export const isolatedRank =
  features.decisionExtensions || import.meta.env.VITE_DEBUG_DECISIONS_ENABLED === 'true';
