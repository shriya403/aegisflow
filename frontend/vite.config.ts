import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwind from '@tailwindcss/vite'
export default defineConfig({plugins:[react(),tailwind()],server:{proxy:{'/api':'http://localhost:8090','/swagger-ui':'http://localhost:8090','/v3':'http://localhost:8090'}}})
