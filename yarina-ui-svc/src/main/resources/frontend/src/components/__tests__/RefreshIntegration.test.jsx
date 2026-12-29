import React from 'react';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import ServicesSection from '../ServicesSection.jsx';
import CatalogsSection from '../CatalogsSection.jsx';
import {
  fetchCatalogTree,
  fetchDataSet,
  fetchServiceEdges,
  fetchServiceVertices,
  fetchServices,
} from '../../api.js';

vi.mock('../../api.js', () => ({
  fetchCatalogTree: vi.fn(),
  fetchServiceEdges: vi.fn(),
  fetchServiceVertices: vi.fn(),
  fetchServices: vi.fn(),
  fetchDataSet: vi.fn(),
  fetchConstraints: vi.fn(),
  fetchLineage: vi.fn(),
  fetchDataSource: vi.fn(),
  fetchStates: vi.fn(),
  fetchScript: vi.fn(),
  fetchDataSetModelScript: vi.fn(),
}));

if (!SVGElement.prototype.getBBox) {
  SVGElement.prototype.getBBox = () => ({ x: 0, y: 0, width: 0, height: 0 });
}

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

const TREE_V1 = [{
  keyName: 'pg',
  badge: 1,
  children: [{
    keyName: 'public',
    badge: 1,
    children: [{ keyName: 'ds.orders', tableName: 'orders', badge: 0, children: [] }],
  }],
}];

beforeEach(() => {
  Object.values({
    fetchCatalogTree,
    fetchDataSet,
    fetchServiceEdges,
    fetchServiceVertices,
    fetchServices,
  }).forEach((fn) => fn.mockReset());
  fetchServiceEdges.mockResolvedValue({});
  fetchServiceVertices.mockResolvedValue({});
  fetchCatalogTree.mockResolvedValue(TREE_V1);
  fetchServices.mockResolvedValue([]);
  fetchDataSet.mockResolvedValue({ keyName: 'ds.orders', columnSchema: [], constraints: {} });
});

describe('ServicesSection refresh', () => {
  it('re-fetches statuses with spinner + disabled button, and keeps old data on error', async () => {
    const first = deferred();
    const second = deferred();
    fetchServices
      .mockImplementationOnce(() => first.promise)
      .mockImplementationOnce(() => second.promise);

    render(<ServicesSection />);
    await act(async () => {
      first.resolve([{ name: 'svc-a', status: 'UP', url: 'http://a', healthCheckUrl: 'http://a/health' }]);
      await first.promise;
    });
    await waitFor(() => expect(screen.getByText('UP')).toBeInTheDocument());

    const edgesCalls = fetchServiceEdges.mock.calls.length;
    const verticesCalls = fetchServiceVertices.mock.calls.length;

    const button = screen.getByRole('button', { name: 'Обновить' });
    fireEvent.click(button);

    await waitFor(() => expect(fetchServices).toHaveBeenCalledTimes(2));
    expect(screen.getByRole('button', { name: 'Загрузка…' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Загрузка…' }).querySelector('.spinner')).not.toBeNull();
    // Old statuses stay visible while loading (no overlay).
    expect(screen.getByText('UP')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Загрузка…' }));
    expect(fetchServices).toHaveBeenCalledTimes(2);

    await act(async () => {
      second.resolve([{ name: 'svc-a', status: 'DOWN', url: 'http://a', healthCheckUrl: 'http://a/health' }]);
      await second.promise;
    });
    await waitFor(() => expect(screen.getByText('DOWN')).toBeInTheDocument());
    expect(screen.getByRole('button', { name: 'Обновить' })).not.toBeDisabled();
    expect(fetchServiceEdges).toHaveBeenCalledTimes(edgesCalls);
    expect(fetchServiceVertices).toHaveBeenCalledTimes(verticesCalls);

    const third = deferred();
    fetchServices.mockImplementationOnce(() => third.promise);
    fireEvent.click(screen.getByRole('button', { name: 'Обновить' }));
    await act(async () => {
      third.reject(new Error('services unavailable'));
      await third.promise.catch(() => {});
    });
    expect(await screen.findByText('Error: services unavailable')).toBeInTheDocument();
    expect(screen.getByText('DOWN')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Обновить' })).not.toBeDisabled();
  });
});

describe('CatalogsSection tree refresh', () => {
  it('re-fetches catalog tree via onRefresh and keeps old tree on error', async () => {
    const first = deferred();
    const second = deferred();
    const onRefresh = vi.fn(() => second.promise);
    fetchCatalogTree.mockImplementationOnce(() => first.promise);

    const { rerender } = render(
      <CatalogsSection catalogs={[]} error="" loading={true} onRefresh={onRefresh} />
    );
    await act(async () => {
      first.resolve(TREE_V1);
      await first.promise;
    });
    rerender(<CatalogsSection catalogs={TREE_V1} error="" loading={false} onRefresh={onRefresh} />);
    expect(screen.getByText('pg')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'Обновить' }));
    expect(onRefresh).toHaveBeenCalledTimes(1);
    rerender(<CatalogsSection catalogs={TREE_V1} error="" loading={true} onRefresh={onRefresh} />);
    expect(screen.getByRole('button', { name: 'Загрузка…' })).toBeDisabled();
    fireEvent.click(screen.getByRole('button', { name: 'Загрузка…' }));
    expect(onRefresh).toHaveBeenCalledTimes(1);

    rerender(<CatalogsSection catalogs={TREE_V1} error="tree failed" loading={false} onRefresh={onRefresh} />);
    expect(screen.getByText('Error: tree failed')).toBeInTheDocument();
    expect(screen.getByText('pg')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Обновить' })).not.toBeDisabled();
  });

  it('resets selection when the selected node disappears after tree refresh', async () => {
    const treeV2 = [{
      keyName: 'mysql',
      children: [{ keyName: 'analytics', children: [] }],
    }];
    const { rerender } = render(
      <CatalogsSection catalogs={TREE_V1} error="" loading={false} onRefresh={() => {}} />
    );
    fireEvent.click(screen.getByText('public'));
    fireEvent.click(screen.getByText('orders'));
    expect(await screen.findByText('Key name')).toBeInTheDocument();

    rerender(<CatalogsSection catalogs={treeV2} error="" loading={false} onRefresh={() => {}} />);
    await waitFor(() => expect(screen.getByText('Select an item in the tree.')).toBeInTheDocument());
  });
});
