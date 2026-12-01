import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './index.css'
import App from './App.tsx'
import WakeGate from './components/WakeGate.tsx'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <WakeGate>
      <App />
    </WakeGate>
  </StrictMode>,
)
