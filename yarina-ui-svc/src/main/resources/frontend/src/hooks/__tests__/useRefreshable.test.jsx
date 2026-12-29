import { act, renderHook, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import useRefreshable from '../useRefreshable.js';

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

describe('useRefreshable', () => {
  it('loads immediately, toggles loading true -> false and sets lastUpdated', async () => {
    const d = deferred();
    const fetcher = vi.fn(() => d.promise);
    const { result } = renderHook(() => useRefreshable(fetcher, []));

    expect(result.current.loading).toBe(true);
    expect(result.current.data).toBeUndefined();
    expect(result.current.lastUpdated).toBeNull();

    await act(async () => {
      d.resolve('first');
      await d.promise;
    });

    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.data).toBe('first');
    expect(result.current.error).toBe('');
    expect(typeof result.current.lastUpdated).toBe('number');
  });

  it('blocks repeated refresh() calls while loading', async () => {
    const d = deferred();
    const fetcher = vi.fn(() => d.promise);
    const { result } = renderHook(() => useRefreshable(fetcher, []));

    await act(async () => {
      result.current.refresh();
      result.current.refresh();
      result.current.refresh();
    });
    expect(fetcher).toHaveBeenCalledTimes(1);

    await act(async () => {
      d.resolve('done');
      await d.promise;
    });
    expect(result.current.loading).toBe(false);
  });

  it('ignores stale results when deps change', async () => {
    const first = deferred();
    const second = deferred();
    const fetcher = vi.fn((key) => (key === 'A' ? first.promise : second.promise));
    const { result, rerender } = renderHook(({ key }) => useRefreshable(() => fetcher(key), [key]), {
      initialProps: { key: 'A' },
    });

    expect(fetcher).toHaveBeenCalledTimes(1);
    rerender({ key: 'B' });
    expect(fetcher).toHaveBeenCalledTimes(2);
    expect(fetcher).toHaveBeenLastCalledWith('B');

    await act(async () => {
      second.resolve('B-data');
      await second.promise;
    });
    expect(result.current.data).toBe('B-data');

    await act(async () => {
      first.resolve('A-data');
      await first.promise;
    });
    expect(result.current.data).toBe('B-data');
  });

  it('sets error on reject, clears it on next refresh and keeps old data', async () => {
    const d1 = deferred();
    const d2 = deferred();
    let call = 0;
    const fetcher = vi.fn(() => {
      call += 1;
      return call === 1 ? d1.promise : d2.promise;
    });
    const { result } = renderHook(() => useRefreshable(fetcher, []));

    await act(async () => {
      d1.resolve('kept-data');
      await d1.promise;
    });
    expect(result.current.data).toBe('kept-data');

    await act(async () => {
      result.current.refresh();
    });
    expect(result.current.error).toBe('');

    await act(async () => {
      d2.reject(new Error('boom'));
      await d2.promise.catch(() => {});
    });
    expect(result.current.error).toBe('boom');
    expect(result.current.data).toBe('kept-data');
    expect(result.current.loading).toBe(false);
  });

  it('supports immediate: false', async () => {
    const fetcher = vi.fn(async () => 'loaded');
    const { result } = renderHook(() => useRefreshable(fetcher, [], { immediate: false }));

    expect(fetcher).not.toHaveBeenCalled();
    await act(async () => {
      result.current.refresh();
    });
    expect(fetcher).toHaveBeenCalledTimes(1);
    expect(result.current.data).toBe('loaded');
  });
});
