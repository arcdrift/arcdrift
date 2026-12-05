import React from 'react';
import ReactDOM from 'react-dom/client';
import { ArcCanvas } from './components/ArcCanvas';

interface ErrorBoundaryState {
  hasError: boolean;
  errorMessage: string;
}

class CanvasErrorBoundary extends React.Component<
  { children: React.ReactNode },
  ErrorBoundaryState
> {
  state: ErrorBoundaryState = { hasError: false, errorMessage: '' };

  static getDerivedStateFromError(error: unknown): ErrorBoundaryState {
    return {
      hasError: true,
      errorMessage: error instanceof Error ? error.message : String(error)
    };
  }

  render() {
    if (this.state.hasError) {
      return (
        <div
          style={{
            width: '100%',
            height: '100%',
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            justifyContent: 'center',
            gap: 12,
            background: '#09090b',
            color: '#f4f4f5',
            padding: 24,
            textAlign: 'center'
          }}
        >
          <div style={{ fontSize: 14, fontWeight: 600 }}>ArcDrift Canvas encountered a rendering error</div>
          <div style={{ fontSize: 12, color: '#a1a1aa', maxWidth: 480 }}>{this.state.errorMessage}</div>
          <button
            type="button"
            className="arc-btn arc-btn-primary"
            onClick={() => this.setState({ hasError: false, errorMessage: '' })}
          >
            Reload Canvas
          </button>
        </div>
      );
    }
    return this.props.children;
  }
}

const rootEl = document.getElementById('root');
if (rootEl) {
  ReactDOM.createRoot(rootEl).render(
    <React.StrictMode>
      <CanvasErrorBoundary>
        <ArcCanvas />
      </CanvasErrorBoundary>
    </React.StrictMode>
  );
}
