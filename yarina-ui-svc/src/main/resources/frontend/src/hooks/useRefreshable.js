import { useCallback, useEffect, useRef, useState } from 'react';

/**
 * Wraps an async fetcher with loading/error state and a manual refresh action.
 *
 * - `refresh()` is a no-op while a request is in flight (double-click / parallel
 *   protection in addition to the disabled button).
 * - Stale results are ignored: if `deps` change or a newer refresh starts, the
 *   previous in-flight response is discarded (requestId guard).
 * - On error the previous `data` is kept (the UI should show the error but not
 *   blank out already loaded content).
 * - On a new refresh the previous `error` is cleared.
 *
 * The `fetcher` is read from a ref, so it does not need to be stable between
 * renders; `deps` controls when the automatic (immediate) load runs and what
 * constitutes a "new" request context (e.g. a selected dataset key).
 *
 * @param {() => Promise<any>} fetcher Async function that returns the data.
 * @param {any[]} deps Dependency list that identifies the request context.
 * @param {{ immediate?: boolean }} [options]
 * @returns {{ data: any, loading: boolean, error: string, refresh: () => void, lastUpdated: number | null }}
 */
export default function useRefreshable(fetcher, deps = [], options = {}) {
  const { immediate = true } = options;
  const [data, setData] = useState(undefined);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [lastUpdated, setLastUpdated] = useState(null);

  const fetcherRef = useRef(fetcher);
  fetcherRef.current = fetcher;

  const requestIdRef = useRef(0);
  const loadingRef = useRef(false);
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      // Invalidate any in-flight request so it can't update state after unmount.
      requestIdRef.current += 1;
      loadingRef.current = false;
    };
  }, []);

  const start = useCallback((force) => {
    if (!force && loadingRef.current) return;
    const id = ++requestIdRef.current;
    loadingRef.current = true;
    setLoading(true);
    setError('');
    let promise;
    try {
      promise = fetcherRef.current();
    } catch (e) {
      promise = Promise.reject(e);
    }
    Promise.resolve(promise)
      .then((result) => {
        if (id !== requestIdRef.current || !mountedRef.current) return;
        setData(result);
        setLastUpdated(Date.now());
      })
      .catch((e) => {
        if (id !== requestIdRef.current || !mountedRef.current) return;
        // Keep previous data on error so the UI can still show stale content.
        setError(e && e.message ? e.message : String(e));
      })
      .finally(() => {
        if (id !== requestIdRef.current) return;
        loadingRef.current = false;
        if (mountedRef.current) setLoading(false);
      });
  }, []);

  useEffect(() => {
    // When the context (deps) changes, any in-flight request for the old context
    // becomes stale. We invalidate it by starting a new request (which bumps the
    // requestId) or, when immediate is false, by bumping the requestId directly.
    if (!immediate) {
      requestIdRef.current += 1;
      loadingRef.current = false;
      setLoading(false);
      return undefined;
    }
    start(true);
    return () => {
      // Invalidate this effect's request on deps change/unmount. The next effect
      // run will also bump via start(true)/the branch above, but this covers the
      // unmount case and makes staleness explicit.
      requestIdRef.current += 1;
      loadingRef.current = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps);

  const refresh = useCallback(() => {
    start(false);
  }, [start]);

  return { data, loading, error, refresh, lastUpdated };
}
