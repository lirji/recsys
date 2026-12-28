import { createContext, useContext } from 'react';
import type { ExposureIdentity } from '../../api/exposure';

export const ConversionActorScopeContext = createContext<ExposureIdentity | null>(null);
export const useConversionActor = () => useContext(ConversionActorScopeContext);
