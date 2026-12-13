import React from 'react';
import { act, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { toast } from 'sonner';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import WorkspaceLayout from '@/app/(workspace)/layout';
import { resetTokenManagerForTests, setSessionTokens } from '@/lib/auth/token-manager';
import type { UserProfileResponse } from '@/lib/types/auth';
import { AuthProvider, useAuth } from '@/providers/auth-provider';

const mockReplace = vi.fn();
let mockPathname = '/admin/analytics';

vi.mock('next/navigation', () => ({
  useRouter: () => ({ replace: mockReplace, push: vi.fn() }),
  usePathname: () => mockPathname,
  useSearchParams: () => new URLSearchParams(),
}));

const ADMIN_USER: UserProfileResponse = {
  id: 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
  email: 'admin@documind.ai',
  fullName: 'System Administrator',
  role: 'SYSTEM_ADMIN',
  departmentId: '11111111-1111-1111-1111-111111111111',
  departmentCode: 'IT',
  departmentName: 'Engineering',
  isActive: true,
  createdAt: '2026-11-26T00:00:00Z',
};

function AuthHarnessProbe() {
  const { status, login } = useAuth();
  return (
    <div>
      <span data-testid="probe-status">{status}</span>
      <button
        type="button"
        onClick={() =>
          void login({ email: 'admin@documind.ai', password: 'Password123!' })
        }
      >
        Trigger Login
      </button>
    </div>
  );
}

describe('WorkspaceLayout & AuthProvider manual logout vs session expiration (A04-03)', () => {
  beforeEach(() => {
    resetTokenManagerForTests();
    mockReplace.mockReset();
    mockPathname = '/admin/analytics';
    vi.stubEnv('NEXT_PUBLIC_API_BASE_URL', 'http://localhost:8081');
  });

  afterEach(() => {
    vi.unstubAllEnvs();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('redirects to clean /login without ?next= when user manually clicks Đăng xuất on /admin/analytics', async () => {
    const user = userEvent.setup();
    setSessionTokens({
      accessToken: 'admin-access',
      refreshToken: 'admin-refresh',
      expiresIn: 900,
    });

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.endsWith('/api/v1/auth/me')) {
          return new Response(JSON.stringify(ADMIN_USER), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          });
        }
        if (url.includes('/api/v1/chat/sessions')) {
          return new Response(
            JSON.stringify({ items: [], page: 0, size: 50, totalElements: 0, totalPages: 0 }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          );
        }
        if (url.endsWith('/api/v1/auth/logout')) {
          return new Response(null, { status: 204 });
        }
        throw new Error(`Unexpected fetch: ${url}`);
      }),
    );

    render(
      <AuthProvider>
        <WorkspaceLayout>
          <div>Admin Analytics Content</div>
        </WorkspaceLayout>
      </AuthProvider>,
    );

    expect(await screen.findByText('Admin Analytics Content')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Đăng xuất' }));

    await waitFor(() => {
      expect(mockReplace).toHaveBeenCalledWith('/login');
    });
    const nextCalls = mockReplace.mock.calls.filter(([target]) =>
      String(target).includes('?next='),
    );
    expect(nextCalls).toEqual([]);
  });

  it('keeps clean /login redirect without ?next= or expired toast when logout hits 401 refresh failure on /documents', async () => {
    const user = userEvent.setup();
    mockPathname = '/documents';
    const toastInfoSpy = vi.spyOn(toast, 'info').mockImplementation(() => '');
    setSessionTokens({
      accessToken: 'admin-access',
      refreshToken: 'admin-refresh',
      expiresIn: 900,
    });

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.endsWith('/api/v1/auth/me')) {
          return new Response(JSON.stringify(ADMIN_USER), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          });
        }
        if (url.includes('/api/v1/chat/sessions')) {
          return new Response(
            JSON.stringify({ items: [], page: 0, size: 50, totalElements: 0, totalPages: 0 }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          );
        }
        if (url.endsWith('/api/v1/auth/logout') || url.endsWith('/api/v1/auth/refresh')) {
          return new Response(
            JSON.stringify({ status: 401, errorCode: 'TOKEN_EXPIRED', detail: 'Expired' }),
            { status: 401, headers: { 'Content-Type': 'application/problem+json' } },
          );
        }
        throw new Error(`Unexpected fetch: ${url}`);
      }),
    );

    render(
      <AuthProvider>
        <WorkspaceLayout>
          <div>Documents Workspace Content</div>
        </WorkspaceLayout>
      </AuthProvider>,
    );

    expect(await screen.findByText('Documents Workspace Content')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Đăng xuất' }));

    await waitFor(() => {
      expect(mockReplace).toHaveBeenCalledWith('/login');
    });
    const nextCalls = mockReplace.mock.calls.filter(([target]) =>
      String(target).includes('?next='),
    );
    expect(nextCalls).toEqual([]);
    expect(toastInfoSpy).not.toHaveBeenCalled();
  });

  it('redirects unauthenticated direct access on /documents to /login?next=%2Fdocuments', async () => {
    mockPathname = '/documents';

    render(
      <AuthProvider>
        <WorkspaceLayout>
          <div>Protected Documents</div>
        </WorkspaceLayout>
      </AuthProvider>,
    );

    await waitFor(() => {
      expect(mockReplace).toHaveBeenCalledWith('/login?next=%2Fdocuments');
    });
  });

  it('preserves ?next=%2Fdocuments on session expiration and resets manual-logout flag upon subsequent login', async () => {
    const user = userEvent.setup();
    mockPathname = '/documents';
    setSessionTokens({
      accessToken: 'admin-access',
      refreshToken: 'admin-refresh',
      expiresIn: 900,
    });

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.endsWith('/api/v1/auth/me')) {
          return new Response(JSON.stringify(ADMIN_USER), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          });
        }
        if (url.includes('/api/v1/chat/sessions')) {
          return new Response(
            JSON.stringify({ items: [], page: 0, size: 50, totalElements: 0, totalPages: 0 }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          );
        }
        if (url.endsWith('/api/v1/auth/logout')) {
          return new Response(null, { status: 204 });
        }
        if (url.endsWith('/api/v1/auth/login')) {
          return new Response(
            JSON.stringify({
              accessToken: 'new-access',
              refreshToken: 'new-refresh',
              tokenType: 'Bearer',
              expiresIn: 900,
              refreshExpiresIn: 604800,
              user: ADMIN_USER,
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          );
        }
        throw new Error(`Unexpected fetch: ${url}`);
      }),
    );

    render(
      <AuthProvider>
        <AuthHarnessProbe />
        <WorkspaceLayout>
          <div>Documents Workspace Content</div>
        </WorkspaceLayout>
      </AuthProvider>,
    );

    expect(await screen.findByText('Documents Workspace Content')).toBeInTheDocument();

    // Step 1: manual logout goes to clean /login
    await user.click(screen.getByRole('button', { name: 'Đăng xuất' }));
    await waitFor(() => {
      expect(mockReplace).toHaveBeenCalledWith('/login');
    });
    expect(
      mockReplace.mock.calls.filter(([target]) => String(target).includes('?next=')),
    ).toEqual([]);

    // Step 2: re-login resets manual logout state
    mockReplace.mockClear();
    await user.click(screen.getByRole('button', { name: 'Trigger Login' }));
    expect(await screen.findByText('Documents Workspace Content')).toBeInTheDocument();

    // Step 3: session expiration via storage revocation restores ?next=%2Fdocuments
    act(() => {
      window.dispatchEvent(
        new StorageEvent('storage', { key: 'documind.refresh_token', newValue: null }),
      );
    });

    await waitFor(() => {
      expect(mockReplace).toHaveBeenCalledWith('/login?next=%2Fdocuments');
    });
  });

  it('renders loading and 503 error fallback in WorkspaceLayout with working retry and clean logout', async () => {
    const user = userEvent.setup();
    mockPathname = '/admin/analytics';
    setSessionTokens({
      accessToken: 'admin-access',
      refreshToken: 'admin-refresh',
      expiresIn: 900,
    });

    let meCallCount = 0;
    let resolveSecondMe!: (value: Response) => void;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.endsWith('/api/v1/auth/me')) {
          meCallCount += 1;
          if (meCallCount === 1) {
            return new Response(
              JSON.stringify({
                status: 503,
                errorCode: 'AUTH_STATE_STORE_UNAVAILABLE',
                detail: 'Redis unavailable',
              }),
              { status: 503, headers: { 'Content-Type': 'application/problem+json' } },
            );
          }
          if (meCallCount === 2) {
            return new Promise<Response>((resolve) => {
              resolveSecondMe = resolve;
            });
          }
          return new Response(JSON.stringify(ADMIN_USER), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          });
        }
        if (url.endsWith('/api/v1/auth/logout')) {
          return new Response(null, { status: 204 });
        }
        throw new Error(`Unexpected fetch: ${url}`);
      }),
    );

    render(
      <AuthProvider>
        <WorkspaceLayout>
          <div>Protected Content</div>
        </WorkspaceLayout>
      </AuthProvider>,
    );

    expect(await screen.findByText('Không thể xác thực phiên làm việc')).toBeInTheDocument();
    expect(
      screen.getByText('Dịch vụ xác thực tạm thời gián đoạn. Vui lòng thử lại sau.'),
    ).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Thử lại' }));
    expect(await screen.findByText('Đang xác thực phiên làm việc...')).toBeInTheDocument();

    resolveSecondMe(
      new Response(
        JSON.stringify({
          status: 503,
          errorCode: 'AUTH_STATE_STORE_UNAVAILABLE',
          detail: 'Redis unavailable',
        }),
        { status: 503, headers: { 'Content-Type': 'application/problem+json' } },
      ),
    );
    expect(await screen.findByText('Không thể xác thực phiên làm việc')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Đăng xuất' }));
    await waitFor(() => {
      expect(mockReplace).toHaveBeenCalledWith('/login');
    });
    expect(
      mockReplace.mock.calls.filter(([target]) => String(target).includes('?next=')),
    ).toEqual([]);
  });
});
