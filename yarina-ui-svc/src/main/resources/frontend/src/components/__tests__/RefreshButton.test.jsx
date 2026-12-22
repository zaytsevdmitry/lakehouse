import React from 'react';
import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import RefreshButton from '../RefreshButton.jsx';

describe('RefreshButton', () => {
  it('is active with the refresh icon when loading is false', () => {
    const onClick = vi.fn();
    render(<RefreshButton loading={false} onClick={onClick} title="Обновить" />);

    const button = screen.getByRole('button', { name: 'Обновить' });
    expect(button).not.toBeDisabled();
    expect(button).toHaveAttribute('aria-busy', 'false');
    expect(button.querySelector('.refresh-btn-icon')).not.toBeNull();
    expect(button.querySelector('.spinner')).toBeNull();

    fireEvent.click(button);
    expect(onClick).toHaveBeenCalledTimes(1);
  });

  it('shows an indeterminate spinner, disables the button and blocks clicks while loading', () => {
    const onClick = vi.fn();
    render(<RefreshButton loading={true} onClick={onClick} />);

    const button = screen.getByRole('button', { name: 'Загрузка…' });
    expect(button).toBeDisabled();
    expect(button).toHaveAttribute('aria-busy', 'true');
    expect(button.querySelector('.spinner')).not.toBeNull();
    expect(button.querySelector('.refresh-btn-icon')).toBeNull();

    fireEvent.click(button);
    expect(onClick).not.toHaveBeenCalled();
  });

  it('includes lastUpdated in the title when idle', () => {
    render(<RefreshButton loading={false} onClick={() => {}} lastUpdated={Date.now()} />);
    const button = screen.getByRole('button');
    expect(button.getAttribute('title')).toMatch(/обновлено:/i);
  });
});
