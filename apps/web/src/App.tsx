import { useEffect, useState } from 'react'
import './App.css'

function App() {
  const [health, setHealth] = useState<'checking' | 'up' | 'down'>('checking')

  useEffect(() => {
    fetch('/api/v1/health')
      .then((response) => {
        if (!response.ok) throw new Error(`HTTP ${response.status}`)
        return response.json()
      })
      .then(() => setHealth('up'))
      .catch(() => setHealth('down'))
  }, [])

  return (
    <main className="shell">
      <p className="eyebrow">HumanCraft Studio</p>
      <h1>Create Naturally. Craft Beautifully.</h1>
      <p className="subtitle">Production platform foundation</p>
      <div className={`health health-${health}`} role="status">
        Platform API: {health}
      </div>
    </main>
  )
}

export default App
