import type { Metadata } from 'next';
import { getSettings } from '@/lib/session';
import { SettingsForm } from './settings-form';

export const metadata: Metadata = { title: 'Configurações · Admin' };

export default async function AdminConfig() {
  const settings = await getSettings();
  return <SettingsForm settings={settings} />;
}
