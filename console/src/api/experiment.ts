import { http } from './client';
import type { ExperimentSnapshot } from './types';

export async function getExperiment(): Promise<ExperimentSnapshot> {
  const { data } = await http.get<ExperimentSnapshot>('/api/experiment');
  return data;
}
