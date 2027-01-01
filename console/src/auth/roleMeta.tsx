import type { ReactNode } from 'react';
import { SafetyCertificateOutlined, ShopOutlined, UserOutlined } from '@ant-design/icons';
import { DEMO_USERS, type Role } from '../api/auth';

export const ROLE_META: Record<
  Role,
  { icon: ReactNode; avatarBg: string; tagColor: string; label: string }
> = {
  ADMIN: {
    icon: <SafetyCertificateOutlined />,
    avatarBg: '#2f54eb',
    tagColor: 'geekblue',
    label: '管理员',
  },
  ADVERTISER: { icon: <ShopOutlined />, avatarBg: '#fa8c16', tagColor: 'orange', label: '广告主' },
  USER: { icon: <UserOutlined />, avatarBg: '#13c2c2', tagColor: 'cyan', label: '用户' },
};

export const DEMO_USER_META: Record<(typeof DEMO_USERS)[number], { role: Role; desc: string }> = {
  admin: { role: 'ADMIN', desc: '管理控制台，按资源授权' },
  advertiser: { role: 'ADVERTISER', desc: '已授权的广告账户和报表' },
  user: { role: 'USER', desc: '个人空间按开放范围使用' },
};
