import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';
import { localApiProxy } from './local-api-proxy';

const local = localApiProxy(process.env);

export default defineConfig({
  ...local,
  plugins: [react(), ...(local.plugins ?? [])],
});
