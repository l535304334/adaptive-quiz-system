import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

const backendPort = process.env.QUIZ_BACKEND_PORT ?? '8080'
if (!/^\d+$/.test(backendPort) || Number(backendPort) < 1 || Number(backendPort) > 65535) {
  throw new Error('QUIZ_BACKEND_PORT must be a port number from 1 to 65535')
}

export default defineConfig({
  plugins: [vue()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
    proxy: {
      '^/api/v1(?:/|$)': `http://127.0.0.1:${backendPort}`,
    },
  },
})
