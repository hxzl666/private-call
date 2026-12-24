import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// Same-origin in production (SFU serves dist). Dev proxy to a local SFU.
export default defineConfig({
  plugins: [react()],
  build: { outDir: 'dist', sourcemap: false, chunkSizeWarningLimit: 1200 },
  server: {
    proxy: {
      '/api': 'http://127.0.0.1:8080',
      '/ws': { target: 'ws://127.0.0.1:8080', ws: true },
    },
  },
});
