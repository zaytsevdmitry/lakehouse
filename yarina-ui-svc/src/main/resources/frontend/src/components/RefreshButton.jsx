import React from 'react';

function formatLastUpdated(ts) {
  if (!ts) return '';
  try {
    return new Date(ts).toLocaleTimeString();
  } catch {
    return '';
  }
}

/**
 * Manual refresh button with an indeterminate spinner and double-click protection.
 *
 * When `loading` is true the button is disabled, shows a spinner instead of the
 * refresh icon, and exposes `aria-busy`/`aria-label` for assistive tech.
 *
 * @param {{
 *   loading: boolean,
 *   onClick: () => void,
 *   lastUpdated?: number | null,
 *   title?: string,
 *   className?: string,
 * }} props
 */
export default function RefreshButton({
  loading,
  onClick,
  lastUpdated = null,
  title = 'Обновить',
  className = '',
}) {
  const updated = formatLastUpdated(lastUpdated);
  const buttonTitle = !loading && updated ? `${title} (обновлено: ${updated})` : title;
  const classes = ['refresh-btn', className].filter(Boolean).join(' ');

  return (
    <button
      type="button"
      className={classes}
      onClick={onClick}
      disabled={loading}
      aria-busy={loading ? 'true' : 'false'}
      aria-label={loading ? 'Загрузка…' : title}
      title={loading ? 'Загрузка…' : buttonTitle}
    >
      {loading ? (
        <span className="spinner refresh-btn-spinner" aria-hidden="true" />
      ) : (
        <svg
          className="refresh-btn-icon"
          width="16"
          height="16"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
          aria-hidden="true"
        >
          <polyline points="23 4 23 10 17 10" />
          <polyline points="1 20 1 14 7 14" />
          <path d="M3.51 9a9 9 0 0 1 14.85-3.36L23 10M1 14l4.64 4.36A9 9 0 0 0 20.49 15" />
        </svg>
      )}
      <span className="refresh-btn-label">{loading ? 'Загрузка…' : 'Refresh'}</span>
    </button>
  );
}
