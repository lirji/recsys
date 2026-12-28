import { requireData, timestamp } from './contract';
import { http } from './client';
import type {
  ServiceHealth,
  SystemApiEndpoint,
  SystemCommandGroup,
  SystemMetrics,
  SystemModule,
  SystemOps,
  SystemOverview,
} from './types';

export async function getSystemOverview(): Promise<SystemOverview> {
  const { data } = await http.get<SystemOverview>('/api/console/system/overview');
  return data;
}

export async function getSystemModules(): Promise<SystemModule[]> {
  const { data } = await http.get<SystemModule[]>('/api/console/system/modules');
  return data;
}

export async function getSystemHealth(): Promise<ServiceHealth[]> {
  const { data } = await http.get<ServiceHealth[]>('/api/console/system/health');
  requireData(Array.isArray(data) && data.length <= 1000);
  for (const row of data) {
    requireData(
      row &&
        [row.kind, row.service, row.name, row.status].every((field) => typeof field === 'string'),
    );
    timestamp(row.checkedAt);
  }
  return data;
}

export async function getSystemMetrics(): Promise<SystemMetrics> {
  const { data } = await http.get<SystemMetrics>('/api/console/system/metrics');
  requireData(data && typeof data.available === 'boolean');
  timestamp(data.checkedAt);
  for (const field of [data.recommendP99Ms, data.recommendAvgMs, data.recommendQps, data.adP99Ms]) {
    requireData(field == null || (Number.isFinite(field) && field >= 0));
  }
  return data;
}

export async function getSystemApis(): Promise<SystemApiEndpoint[]> {
  const { data } = await http.get<SystemApiEndpoint[]>('/api/console/system/apis');
  return data;
}

export async function getSystemCommands(): Promise<SystemCommandGroup[]> {
  const { data } = await http.get<SystemCommandGroup[]>('/api/console/system/commands');
  return data;
}

export async function getSystemOps(): Promise<SystemOps> {
  const { data } = await http.get<SystemOps>('/api/console/system/ops');
  return data;
}
