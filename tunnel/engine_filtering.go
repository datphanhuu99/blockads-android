package tunnel

// SetFilteringEnabled changes filtering without rebuilding the VPN or tailnet.
func (e *Engine) SetFilteringEnabled(enabled bool) {
	e.filteringDisabled.Store(!enabled)
}

// IsFilteringEnabled reports whether new policy decisions apply filtering.
func (e *Engine) IsFilteringEnabled() bool { return !e.filteringDisabled.Load() }
