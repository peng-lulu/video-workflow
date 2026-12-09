
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'
import path from 'path'

export default defineConfig({
  plugins: [react(), tailwindcss()],
  resolve: {
    alias: {
      '@': path.resolve(__dirname, './src'),
    },
  },
  server: {
    host: true,
    port: 5175,
    proxy: {
      '/api': {
        target: 'http://localhost:8081',
        changeOrigin: true,
        timeout: 300000,
        proxyTimeout: 300000,
      },
      '/media': {
        target: 'http://localhost:8081',
        changeOrigin: true,
      },
      // 模板 still 预览图（后端 WebConfig 映射 /templates/openmotion/**）
      '/templates': {
        target: 'http://localhost:8081',
        changeOrigin: true,
      },
      '/picgo': {
        target: 'http://127.0.0.1:36677',
        changeOrigin: true,
        rewrite: (p) => p.replace(/^\/picgo/, ''),
      },
    },
  },
})
