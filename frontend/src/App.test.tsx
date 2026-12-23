import { fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';

vi.mock('./api', () => ({
  ApiError: class extends Error {
    constructor(message: string, readonly status: number) { super(message); }
  },
  completeOidcCallbackIfPresent: vi.fn(() => Promise.resolve(false)),
  authToken: { get: vi.fn(() => undefined), set: vi.fn(), clear: vi.fn() },
  api: {
    me: vi.fn(),
    events: vi.fn(),
    listWishlist: vi.fn(),
    notificationInbox: vi.fn(),
    authConfig: vi.fn(() => Promise.resolve({ mode: 'LOCAL', scopes: [] }))
  }
}));

import { ApiError, api, authToken } from './api';

describe('App guest storefront', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.me).mockRejectedValue(new ApiError('Authentication required', 401));
    vi.mocked(api.events).mockResolvedValue({
      content: [], totalElements: 0, totalPages: 0, number: 0, size: 24, first: true, last: true
    } as never);
  });

  it('renders the public marketplace after an unauthenticated identity response', async () => {
    render(<App />);

    expect(await screen.findByRole('heading', { name: '마켓플레이스' })).toBeInTheDocument();
    expect(screen.getByText('방문자')).toBeInTheDocument();
  });

  it('opens login when a guest tries to enter seller tools', async () => {
    render(<App />);

    fireEvent.click(await screen.findByRole('button', { name: /상품 판매/ }));

    expect(await screen.findByRole('heading', { name: '로그인' })).toBeInTheDocument();
    expect(screen.getByText('계속하려면 로그인해 주세요.')).toBeInTheDocument();
  });

  it('drops a sign-in the server no longer accepts before loading the public marketplace', async () => {
    let token: string | undefined = 'signed-before-a-restart';
    vi.mocked(authToken.get).mockImplementation(() => token);
    vi.mocked(authToken.clear).mockImplementation(() => { token = undefined; });
    vi.mocked(api.events).mockImplementation(() => token
      ? Promise.reject(new ApiError('Invalid token', 401))
      : Promise.resolve({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 24, first: true, last: true } as never));

    render(<App />);

    expect(await screen.findByRole('heading', { name: '마켓플레이스' })).toBeInTheDocument();
    expect(screen.getByText('로그인이 만료되었습니다. 다시 로그인해 주세요.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '로그인' })).toBeInTheDocument();
    expect(authToken.clear).toHaveBeenCalledTimes(1);
    expect(api.events).toHaveBeenCalledTimes(1);
    vi.mocked(authToken.get).mockReset();
    vi.mocked(authToken.clear).mockReset();
  });
});
