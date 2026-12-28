import { createContext, useContext } from 'react';
import type { ExposureIdentity } from '../../api/exposure';

export const ExposureScopeContext = createContext<ExposureIdentity | null>(null);
export const useExposureScope = () => useContext(ExposureScopeContext);
