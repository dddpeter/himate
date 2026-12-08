import { Component, type ReactNode } from 'react'

interface PanelErrorBoundaryProps {
  children: ReactNode
}

interface PanelErrorBoundaryState {
  error: Error | null
}

/**
 * 局部错误边界：子树（终端面板）渲染/副作用抛异常时只塌这一块并给重试入口，
 * 不再让整个应用白屏。外层不需要捕获逻辑——重新打开面板（卸载/重挂）即重置。
 */
export default class PanelErrorBoundary extends Component<PanelErrorBoundaryProps, PanelErrorBoundaryState> {
  state: PanelErrorBoundaryState = { error: null }

  static getDerivedStateFromError(error: Error): PanelErrorBoundaryState {
    return { error }
  }

  render() {
    if (this.state.error) {
      return (
        <div className="panel-error-boundary" role="alert">
          <span className="panel-error-boundary__text">终端面板崩溃：{this.state.error.message}</span>
          <button
            type="button"
            className="settings-btn"
            onClick={() => this.setState({ error: null })}
          >
            重试
          </button>
        </div>
      )
    }
    return this.props.children
  }
}
