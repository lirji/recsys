import { AUTH_MODE } from './auth';
import { features } from './features';

/** 构建开关只控制入口。本人能力使用受权的 OIDC 会话，演示身份不参与。 */
export const personalEnabled = AUTH_MODE === 'oidc' && features.personal;
export const personalSessions = personalEnabled && features.personalSessions;
export const personalSearch = personalEnabled && features.personalSearch;
export const personalSuggestions = personalSearch && features.personalSuggestions;
export const personalImages = personalSearch && features.personalImages;
