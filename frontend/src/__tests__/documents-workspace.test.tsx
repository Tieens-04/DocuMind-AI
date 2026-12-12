import React from 'react';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { toast } from 'sonner';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import DocumentsPage from '@/app/(workspace)/documents/page';
import { resetTokenManagerForTests, setSessionTokens } from '@/lib/auth/token-manager';
import type { Role, UserProfileResponse } from '@/lib/types/auth';
import { MAX_DOCUMENT_SIZE_BYTES, type DocumentResponse } from '@/lib/types/documents';
import { installMockXhr } from './helpers/mock-xhr';

let mockUser: UserProfileResponse;

vi.mock('@/providers/auth-provider', () => ({
  useAuth: () => ({
    user: mockUser,
    status: 'authenticated',
    bootstrapError: null,
    login: vi.fn(),
    logout: vi.fn(),
    retryBootstrap: vi.fn(),
  }),
}));

function buildUser(role: Role, departmentId: string | null = 'dept-it'): UserProfileResponse {
  return {
    id: 'user-1',
    email: `${role.toLowerCase()}@documind.ai`,
    fullName: role === 'SYSTEM_ADMIN' ? 'Admin User' : 'Department Manager',
    role,
    departmentId,
    departmentCode: departmentId ? 'IT' : null,
    departmentName: departmentId ? 'Engineering' : null,
    isActive: true,
    createdAt: '2026-11-26T00:00:00Z',
  };
}

function buildDoc(overrides: Partial<DocumentResponse> = {}): DocumentResponse {
  return {
    id: 'doc-1',
    departmentId: 'dept-it',
    uploadedBy: 'user-1',
    originalName: 'Tài liệu nội bộ.pdf',
    fileExtension: 'pdf',
    mimeType: 'application/pdf',
    fileSizeBytes: 10240,
    fileHash: 'hash-1',
    accessLevel: 'DEPARTMENT',
    status: 'COMPLETED',
    currentVersion: 1,
    chunkCount: 8,
    errorMessage: null,
    createdAt: '2026-11-27T09:00:00Z',
    updatedAt: '2026-11-27T09:05:00Z',
    ...overrides,
  };
}

function createFakePreviewWindow() {
  const win = {
    opener: window as Window | null,
    closed: false,
    location: {
      replace: vi.fn(),
    },
    close: vi.fn(() => {
      win.closed = true;
    }),
  };
  return win;
}

describe('DocumentsPage workspace integration', () => {
  beforeEach(() => {
    resetTokenManagerForTests();
    mockUser = buildUser('DEPARTMENT_MANAGER', 'dept-it');
    vi.stubEnv('NEXT_PUBLIC_API_BASE_URL', 'http://localhost:8081');
    setSessionTokens({
      accessToken: 'manager-access-token',
      refreshToken: 'manager-refresh-token',
      expiresIn: 900,
    });
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => 'visible',
    });
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllEnvs();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('validates invalid file types, 0-byte files, and >50MB files, and hides Admin department selector for DEPARTMENT_MANAGER', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () =>
        new Response(
          JSON.stringify({ items: [], page: 0, size: 100, totalElements: 0, totalPages: 0 }),
          { status: 200 },
        ),
      ),
    );

    render(<DocumentsPage />);

    await waitFor(() => {
      expect(screen.getByText(/Kho tài liệu hiện chưa có tệp nào/i)).toBeInTheDocument();
    });

    expect(screen.queryByLabelText(/Phòng ban sở hữu/i)).not.toBeInTheDocument();
    expect(screen.queryByLabelText(/Lọc theo phòng ban/i)).not.toBeInTheDocument();

    const fileInput = screen.getByLabelText('Chọn tệp tải lên') as HTMLInputElement;
    expect(fileInput).toHaveAttribute('tabindex', '-1');

    const badExt = new File(['bad'], 'malware.exe', { type: 'application/octet-stream' });
    const emptyFile = new File([], 'empty.pdf', { type: 'application/pdf' });
    const tooLarge = new File(['x'], 'huge.pdf', { type: 'application/pdf' });
    Object.defineProperty(tooLarge, 'size', { value: MAX_DOCUMENT_SIZE_BYTES + 10 });

    fireEvent.change(fileInput, { target: { files: [badExt, emptyFile, tooLarge] } });

    expect(await screen.findByText(/malware\.exe: Chỉ hỗ trợ tệp/i)).toBeInTheDocument();
    expect(screen.getByText(/empty\.pdf: Tệp rỗng/i)).toBeInTheDocument();
    expect(screen.getByText(/huge\.pdf: Tệp vượt quá giới hạn tối đa 50 MB/i)).toBeInTheDocument();
  });

  it('requires department selection for SYSTEM_ADMIN without departmentId, supports drop + active XHR abort, and resumes queued files even if 429-paused item is cancelled', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    mockUser = buildUser('SYSTEM_ADMIN', null);

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.includes('/api/v1/admin/departments')) {
          return new Response(
            JSON.stringify({
              items: [
                {
                  id: 'dept-hr',
                  code: 'HR',
                  name: 'Nhân sự',
                  description: null,
                  cacheVersion: 1,
                  createdAt: '2026-11-26T00:00:00Z',
                  updatedAt: '2026-11-26T00:00:00Z',
                },
              ],
              page: 0,
              size: 100,
              totalElements: 1,
              totalPages: 1,
            }),
            { status: 200 },
          );
        }
        return new Response(
          JSON.stringify({ items: [], page: 0, size: 100, totalElements: 0, totalPages: 0 }),
          { status: 200 },
        );
      }),
    );

    const xhrCalls = installMockXhr(() => {});

    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    render(<DocumentsPage />);

    const deptSelect = await screen.findByLabelText(/Phòng ban sở hữu/i);
    await waitFor(() => {
      expect(within(deptSelect).getByRole('option', { name: 'HR - Nhân sự' })).toBeInTheDocument();
    });

    const selectButton = screen.getByRole('button', { name: 'Chọn tệp từ máy tính' });
    const fileInput = screen.getByLabelText('Chọn tệp tải lên');
    expect(selectButton).toBeDisabled();
    expect(fileInput).toBeDisabled();

    await user.selectOptions(deptSelect, 'dept-hr');
    expect(selectButton).toBeEnabled();
    expect(fileInput).toBeEnabled();

    const f1 = new File(['one'], 'first.pdf', { type: 'application/pdf' });
    const f2 = new File(['two'], 'second.docx', {
      type: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
    });
    const f3 = new File(['three'], 'third.txt', { type: 'text/plain' });

    const dropZone = screen.getByText(/Kéo và thả tài liệu vào đây/i).closest('div')!;
    fireEvent.drop(dropZone, { dataTransfer: { files: [f1, f2, f3] } });

    await waitFor(() => {
      expect(xhrCalls).toHaveLength(1);
    });
    expect(xhrCalls[0].url).toContain('departmentId=dept-hr');
    expect(xhrCalls[0].url).toContain('accessLevel=DEPARTMENT');

    act(() => {
      xhrCalls[0].emitProgress(60, 100);
    });
    expect(screen.getByRole('progressbar', { name: 'Tiến trình tải lên first.pdf' })).toHaveValue(60);
    expect(screen.getByText('60%')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Hủy tải lên first.pdf' }));
    expect(xhrCalls[0].aborted).toBe(true);

    await waitFor(() => {
      expect(xhrCalls).toHaveLength(2);
    });
    expect(xhrCalls[1].fileName).toBe('second.docx');

    act(() => {
      xhrCalls[1].respond(
        429,
        { status: 429, errorCode: 'RATE_LIMIT_EXCEEDED', detail: 'Too many uploads' },
        { 'Retry-After': '2' },
      );
    });

    expect(
      await screen.findByText(/Đạt giới hạn tải lên\. Hàng đợi tự động tiếp tục sau 2s/i),
    ).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Hủy tải lên second.docx' }));

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2050);
    });

    await waitFor(() => {
      expect(xhrCalls).toHaveLength(3);
    });
    expect(xhrCalls[2].fileName).toBe('third.txt');

    act(() => {
      xhrCalls[2].respond(
        202,
        buildDoc({
          id: 'doc-third',
          departmentId: 'dept-hr',
          originalName: 'third.txt',
          fileExtension: 'txt',
          status: 'COMPLETED',
        }),
      );
    });

    const tableRegion = screen.getByRole('region', { name: 'Danh sách tài liệu' });
    await waitFor(() => {
      expect(within(tableRegion).getByText('third.txt')).toBeInTheDocument();
    });
  });

  it('supports Vietnamese accent-insensitive search, server filters, conditional 2.5s polling, and stops polling on 404 or COMPLETED', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    let visibility: DocumentVisibilityState = 'visible';
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => visibility,
    });

    const pendingDoc = buildDoc({
      id: 'doc-pending',
      originalName: 'Chính sách nghỉ phép.pdf',
      status: 'PENDING',
      chunkCount: 0,
    });
    const deletedPendingDoc = buildDoc({
      id: 'doc-gone',
      originalName: 'Tài liệu đã xóa.pdf',
      status: 'PENDING',
      chunkCount: 0,
    });
    const failedDoc = buildDoc({
      id: 'doc-failed',
      originalName: 'Tài liệu lỗi.docx',
      status: 'FAILED',
      errorMessage: 'Không thể giải mã tệp DOCX.',
    });

    let statusCallCount = 0;
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes('/api/v1/documents/doc-gone/status')) {
        return new Response(
          JSON.stringify({ status: 404, errorCode: 'RESOURCE_NOT_FOUND', detail: 'Not found' }),
          { status: 404 },
        );
      }
      if (url.includes('/api/v1/documents/doc-pending/status')) {
        statusCallCount += 1;
        if (statusCallCount === 1) {
          return new Response(
            JSON.stringify({
              id: 'doc-pending',
              status: 'PROCESSING',
              chunkCount: 0,
              currentVersion: 1,
              errorMessage: null,
              updatedAt: '2026-11-27T09:05:05Z',
            }),
            { status: 200 },
          );
        }
        return new Response(
          JSON.stringify({
            id: 'doc-pending',
            status: 'COMPLETED',
            chunkCount: 14,
            currentVersion: 1,
            errorMessage: null,
            updatedAt: '2026-11-27T09:05:10Z',
          }),
          { status: 200 },
        );
      }

      if (url.includes('status=FAILED')) {
        return new Response(
          JSON.stringify({
            items: [failedDoc],
            page: 0,
            size: 100,
            totalElements: 1,
            totalPages: 1,
          }),
          { status: 200 },
        );
      }

      return new Response(
        JSON.stringify({
          items: [pendingDoc, deletedPendingDoc, failedDoc],
          page: 0,
          size: 100,
          totalElements: 3,
          totalPages: 1,
        }),
        { status: 200 },
      );
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    render(<DocumentsPage />);

    expect(await screen.findByText('Chính sách nghỉ phép.pdf')).toBeInTheDocument();
    expect(screen.getByText('Tài liệu đã xóa.pdf')).toBeInTheDocument();
    expect(screen.getByText('Không thể giải mã tệp DOCX.')).toBeInTheDocument();
    expect(screen.getByText(/Đang theo dõi 2 tài liệu/i)).toBeInTheDocument();

    act(() => {
      visibility = 'hidden';
      document.dispatchEvent(new Event('visibilitychange'));
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000);
    });
    expect(statusCallCount).toBe(0);

    act(() => {
      visibility = 'visible';
      document.dispatchEvent(new Event('visibilitychange'));
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2550);
    });
    expect(statusCallCount).toBe(1);
    await waitFor(() => {
      expect(screen.queryByText('Tài liệu đã xóa.pdf')).not.toBeInTheDocument();
    });
    const pendingRow = screen.getByText('Chính sách nghỉ phép.pdf').closest('tr')!;
    expect(await within(pendingRow).findByText('Đang xử lý')).toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2550);
    });
    expect(statusCallCount).toBe(2);
    expect(await screen.findByText('14 đoạn')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: /Hỏi AI ngay/i })).toHaveAttribute('href', '/chat');
    expect(screen.queryByText(/Đang theo dõi/i)).not.toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(6000);
    });
    expect(statusCallCount).toBe(2);

    const searchInput = screen.getByPlaceholderText('Tìm theo tên tài liệu...');
    await user.type(searchInput, 'chinh sach');
    expect(screen.getByText('Chính sách nghỉ phép.pdf')).toBeInTheDocument();
    expect(screen.queryByText('Tài liệu lỗi.docx')).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Xóa từ khóa tìm kiếm' }));
    await user.selectOptions(screen.getByLabelText('Lọc theo trạng thái'), 'FAILED');
    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        expect.stringContaining('status=FAILED'),
        expect.anything(),
      );
    });
  });

  it('uses list polling fallback when > 5 documents are pending/processing', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const sixPending = Array.from({ length: 6 }, (_, index) =>
      buildDoc({
        id: `doc-p-${index}`,
        originalName: `Batch-${index}.pdf`,
        status: 'PENDING',
        chunkCount: 0,
      }),
    );

    let listCallCount = 0;
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes('/status')) {
        throw new Error('Should not call per-doc /status when > 5 docs are pending');
      }
      listCallCount += 1;
      const items =
        listCallCount === 1
          ? sixPending
          : sixPending.map((doc) => ({ ...doc, status: 'COMPLETED' as const, chunkCount: 5 }));
      return new Response(
        JSON.stringify({ items, page: 0, size: 100, totalElements: 6, totalPages: 1 }),
        { status: 200 },
      );
    });
    vi.stubGlobal('fetch', fetchMock);

    render(<DocumentsPage />);

    expect(await screen.findByText('Batch-0.pdf')).toBeInTheDocument();
    expect(screen.getByText(/Đang theo dõi 6 tài liệu/i)).toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2550);
    });

    expect(listCallCount).toBe(2);
    expect(screen.queryByText(/Đang theo dõi/i)).not.toBeInTheDocument();
  });

  it('continues >5 list polling when a concurrent refresh increments mutationSeqRef without changing inFlightKey', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const sixPending = Array.from({ length: 6 }, (_, index) =>
      buildDoc({
        id: `doc-p-${index}`,
        originalName: `Batch-${index}.pdf`,
        status: 'PENDING',
        chunkCount: 0,
      }),
    );

    let resolveInFlightPoll: ((response: Response) => void) | null = null;
    let listCallCount = 0;
    const fetchMock = vi.fn(async () => {
      listCallCount += 1;
      if (listCallCount === 1) {
        return new Response(
          JSON.stringify({ items: sixPending, page: 0, size: 100, totalElements: 6, totalPages: 1 }),
          { status: 200 },
        );
      }
      if (listCallCount === 2) {
        return new Promise<Response>((resolve) => {
          resolveInFlightPoll = resolve;
        });
      }
      if (listCallCount === 3) {
        return new Response(
          JSON.stringify({ items: sixPending, page: 0, size: 100, totalElements: 6, totalPages: 1 }),
          { status: 200 },
        );
      }
      const completed = sixPending.map((doc) => ({
        ...doc,
        status: 'COMPLETED' as const,
        chunkCount: 5,
      }));
      return new Response(
        JSON.stringify({ items: completed, page: 0, size: 100, totalElements: 6, totalPages: 1 }),
        { status: 200 },
      );
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    render(<DocumentsPage />);

    expect(await screen.findByText('Batch-0.pdf')).toBeInTheDocument();
    expect(screen.getByText(/Đang theo dõi 6 tài liệu/i)).toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2550);
    });
    expect(listCallCount).toBe(2);
    expect(resolveInFlightPoll).not.toBeNull();

    await user.click(screen.getByRole('button', { name: /Làm mới/i }));
    await waitFor(() => {
      expect(listCallCount).toBe(3);
    });

    const staleItems = sixPending.map((doc, idx) =>
      idx === 0 ? { ...doc, originalName: 'Stale-Poll-Snapshot.pdf' } : doc,
    );
    await act(async () => {
      resolveInFlightPoll?.(
        new Response(
          JSON.stringify({ items: staleItems, page: 0, size: 100, totalElements: 6, totalPages: 1 }),
          { status: 200 },
        ),
      );
      await Promise.resolve();
    });
    expect(screen.queryByText('Stale-Poll-Snapshot.pdf')).not.toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2550);
    });
    expect(listCallCount).toBe(4);
    await waitFor(() => {
      expect(screen.queryByText(/Đang theo dõi/i)).not.toBeInTheDocument();
    });
  });

  it('enforces RBAC row guards, blocks unsafe preview URLs, resumes polling on Replace v1->v2, isolates Replace close/reopen races, validates Edit extension, and deletes cleanly', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const ownDoc = buildDoc({
      id: 'doc-own',
      departmentId: 'dept-it',
      originalName: 'Sổ tay kỹ thuật.pdf',
      accessLevel: 'DEPARTMENT',
      currentVersion: 1,
    });
    const otherDeptPublicDoc = buildDoc({
      id: 'doc-public-hr',
      departmentId: 'dept-hr',
      originalName: 'Quy chế công ty.pdf',
      accessLevel: 'PUBLIC',
      currentVersion: 3,
    });

    const openedWindows: Array<ReturnType<typeof createFakePreviewWindow>> = [];
    const openSpy = vi.fn(() => {
      const win = createFakePreviewWindow();
      openedWindows.push(win);
      return win as unknown as Window;
    });
    vi.stubGlobal('open', openSpy);
    const toastErrorSpy = vi.spyOn(toast, 'error').mockImplementation(() => '');

    let previewMode: 'safe' | 'unsafe' = 'unsafe';
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith('/api/v1/documents/doc-own/preview-url')) {
        const previewUrl =
          previewMode === 'unsafe'
            ? '/\\evil.com'
            : 'http://localhost:9000/signed/doc-own.pdf';
        return new Response(
          JSON.stringify({
            documentId: 'doc-own',
            originalName: 'Sổ tay kỹ thuật.pdf',
            mimeType: 'application/pdf',
            fileExtension: 'pdf',
            currentVersion: 1,
            pageNumber: null,
            previewUrl,
            expiresAt: '2026-11-27T11:00:00Z',
          }),
          { status: 200 },
        );
      }
      if (url.endsWith('/api/v1/documents/doc-own/status')) {
        return new Response(
          JSON.stringify({
            id: 'doc-own',
            status: 'COMPLETED',
            chunkCount: 19,
            currentVersion: 2,
            errorMessage: null,
            updatedAt: '2026-11-27T09:10:00Z',
          }),
          { status: 200 },
        );
      }
      if (url.endsWith('/api/v1/documents/doc-own') && init?.method === 'PATCH') {
        expect(JSON.parse(String(init.body))).toEqual({
          originalName: 'Sổ tay kỹ thuật mới.pdf',
          accessLevel: 'PUBLIC',
        });
        return new Response(
          JSON.stringify({
            ...ownDoc,
            currentVersion: 2,
            chunkCount: 19,
            originalName: 'Sổ tay kỹ thuật mới.pdf',
            accessLevel: 'PUBLIC',
          }),
          { status: 200 },
        );
      }
      if (url.endsWith('/api/v1/documents/doc-own') && init?.method === 'DELETE') {
        return new Response(null, { status: 204 });
      }
      return new Response(
        JSON.stringify({
          items: [ownDoc, otherDeptPublicDoc],
          page: 0,
          size: 100,
          totalElements: 2,
          totalPages: 1,
        }),
        { status: 200 },
      );
    });
    vi.stubGlobal('fetch', fetchMock);

    const xhrCalls = installMockXhr(() => {});

    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    render(<DocumentsPage />);

    expect(await screen.findByText('Sổ tay kỹ thuật.pdf')).toBeInTheDocument();
    expect(screen.getByText('Quy chế công ty.pdf')).toBeInTheDocument();

    const readOnlyRow = screen.getByText('Quy chế công ty.pdf').closest('tr')!;
    expect(within(readOnlyRow).getByText('Chỉ đọc')).toBeInTheDocument();
    expect(
      within(readOnlyRow).queryByRole('button', { name: /Cập nhật phiên bản mới/i }),
    ).not.toBeInTheDocument();
    expect(
      within(readOnlyRow).queryByRole('button', { name: /Xóa Quy chế công ty\.pdf/i }),
    ).not.toBeInTheDocument();
    expect(
      within(readOnlyRow).getByRole('button', { name: 'Xem trước Quy chế công ty.pdf' }),
    ).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Xem trước Sổ tay kỹ thuật.pdf' }));
    expect(openSpy).toHaveBeenCalledTimes(1);
    expect(openSpy).toHaveBeenLastCalledWith('', '_blank');
    expect(openedWindows[0].opener).toBeNull();
    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        expect.stringContaining('/doc-own/preview-url'),
        expect.anything(),
      );
      expect(toastErrorSpy).toHaveBeenCalledWith('Liên kết xem trước không hợp lệ.');
    });
    expect(openedWindows[0].location.replace).not.toHaveBeenCalled();
    expect(openedWindows[0].close).toHaveBeenCalledTimes(1);

    toastErrorSpy.mockClear();
    previewMode = 'safe';
    await user.click(screen.getByRole('button', { name: 'Xem trước Sổ tay kỹ thuật.pdf' }));
    expect(openSpy).toHaveBeenCalledTimes(2);
    expect(openSpy).toHaveBeenLastCalledWith('', '_blank');
    expect(openedWindows[1].opener).toBeNull();
    await waitFor(() => {
      expect(openedWindows[1].location.replace).toHaveBeenCalledWith(
        'http://localhost:9000/signed/doc-own.pdf',
      );
    });
    expect(openedWindows[1].close).not.toHaveBeenCalled();
    expect(toastErrorSpy).not.toHaveBeenCalled();

    await user.click(
      screen.getByRole('button', { name: 'Cập nhật phiên bản mới cho Sổ tay kỹ thuật.pdf' }),
    );
    let dialog = await screen.findByRole('dialog');
    fireEvent.change(within(dialog).getByLabelText(/Chọn tệp mới/i), {
      target: { files: [new File(['v2-abort'], 'abort.pdf', { type: 'application/pdf' })] },
    });
    await user.click(within(dialog).getByRole('button', { name: 'Cập nhật phiên bản' }));
    await waitFor(() => {
      expect(xhrCalls).toHaveLength(1);
    });

    await user.click(within(dialog).getByRole('button', { name: 'Hủy tải lên' }));
    expect(xhrCalls[0].aborted).toBe(true);

    await user.click(
      screen.getByRole('button', { name: 'Cập nhật phiên bản mới cho Sổ tay kỹ thuật.pdf' }),
    );
    dialog = await screen.findByRole('dialog');
    fireEvent.change(within(dialog).getByLabelText(/Chọn tệp mới/i), {
      target: { files: [new File(['v2'], 'manual-v2.pdf', { type: 'application/pdf' })] },
    });
    await user.click(within(dialog).getByRole('button', { name: 'Cập nhật phiên bản' }));

    await waitFor(() => {
      expect(xhrCalls).toHaveLength(2);
      expect(xhrCalls[1].method).toBe('PUT');
    });

    act(() => {
      xhrCalls[1].emitProgress(100, 100);
      xhrCalls[1].respond(202, {
        ...ownDoc,
        currentVersion: 2,
        status: 'PENDING',
        chunkCount: 0,
      });
    });

    expect(await screen.findByText('v2')).toBeInTheDocument();
    expect(screen.getByText(/Đang theo dõi 1 tài liệu/i)).toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2550);
    });
    expect(await screen.findByText('19 đoạn')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Sửa thông tin Sổ tay kỹ thuật.pdf' }));
    const editDialog = await screen.findByRole('dialog');
    const nameInput = within(editDialog).getByLabelText('Tên tài liệu');
    await user.clear(nameInput);
    await user.type(nameInput, 'Thiếu đuôi');
    await user.click(within(editDialog).getByRole('button', { name: 'Lưu thay đổi' }));
    expect(
      await within(editDialog).findByText(/phải giữ nguyên phần mở rộng \.pdf/i),
    ).toBeInTheDocument();

    await user.clear(nameInput);
    await user.type(nameInput, 'Sổ tay kỹ thuật mới.pdf');
    await user.selectOptions(within(editDialog).getByLabelText('Mức quyền truy cập'), 'PUBLIC');
    await user.click(within(editDialog).getByRole('button', { name: 'Lưu thay đổi' }));

    expect(await screen.findByText('Sổ tay kỹ thuật mới.pdf')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Xóa Sổ tay kỹ thuật mới.pdf' }));
    const deleteDialog = await screen.findByRole('dialog');
    expect(within(deleteDialog).getByText(/không thể khôi phục/i)).toBeInTheDocument();
    await user.click(within(deleteDialog).getByRole('button', { name: 'Xóa vĩnh viễn' }));

    await waitFor(() => {
      expect(screen.queryByText('Sổ tay kỹ thuật mới.pdf')).not.toBeInTheDocument();
    });
  });

  it('keeps fallback department option in EditDocumentDialog for SYSTEM_ADMIN when department lookup fails', async () => {
    mockUser = buildUser('SYSTEM_ADMIN', null);
    const adminDoc = buildDoc({
      id: 'doc-admin-1',
      departmentId: 'dept-legacy-uuid',
      originalName: 'Bao cao.pdf',
    });

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.includes('/api/v1/admin/departments')) {
          return new Response(JSON.stringify({ status: 500, detail: 'Unavailable' }), {
            status: 500,
          });
        }
        return new Response(
          JSON.stringify({
            items: [adminDoc],
            page: 0,
            size: 100,
            totalElements: 1,
            totalPages: 1,
          }),
          { status: 200 },
        );
      }),
    );

    const user = userEvent.setup();
    render(<DocumentsPage />);

    expect(await screen.findByText('Bao cao.pdf')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Sửa thông tin Bao cao.pdf' }));
    const editDialog = await screen.findByRole('dialog');
    const deptSelect = within(editDialog).getByLabelText('Phòng ban sở hữu') as HTMLSelectElement;
    expect(deptSelect).toBeDisabled();
    expect(deptSelect.value).toBe('dept-legacy-uuid');
  });

  it('dispatches debounced server-side search query q and resets page to 0', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const requestedUrls: string[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        requestedUrls.push(url);
        return new Response(
          JSON.stringify({
            items: [buildDoc({ originalName: 'Quy chế bảo mật.pdf' })],
            page: 0,
            size: 100,
            totalElements: 1,
            totalPages: 1,
          }),
          { status: 200 },
        );
      }),
    );

    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    render(<DocumentsPage />);

    expect(await screen.findByText('Quy chế bảo mật.pdf')).toBeInTheDocument();
    const searchInput = screen.getByPlaceholderText('Tìm theo tên tài liệu...');
    await user.type(searchInput, 'bao mat');

    await act(async () => {
      await vi.advanceTimersByTimeAsync(300);
    });

    await waitFor(() => {
      expect(
        requestedUrls.some((u) => u.includes('/api/v1/documents?') && u.includes('q=bao+mat') && u.includes('page=0')),
      ).toBe(true);
    });
  });

  it('does not fire duplicate un-filtered page=0 request before 250ms when searching from page > 0', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const requestedUrls: string[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        requestedUrls.push(url);
        const isPage1 = url.includes('page=1');
        return new Response(
          JSON.stringify({
            items: [buildDoc({ id: isPage1 ? 'doc-p1' : 'doc-p0', originalName: 'Quy chế bảo mật.pdf' })],
            page: isPage1 ? 1 : 0,
            size: 100,
            totalElements: 200,
            totalPages: 2,
          }),
          { status: 200 },
        );
      }),
    );

    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    render(<DocumentsPage />);

    expect(await screen.findByText('Quy chế bảo mật.pdf')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Sau' }));
    await waitFor(() => {
      expect(requestedUrls.some((u) => u.includes('page=1'))).toBe(true);
    });

    const countBeforeSearch = requestedUrls.length;
    const searchInput = screen.getByPlaceholderText('Tìm theo tên tài liệu...');
    await user.type(searchInput, 'bao mat');

    // Before 250ms debounce elapses, zero premature page=0 requests are dispatched
    await act(async () => {
      await vi.advanceTimersByTimeAsync(150);
    });
    expect(requestedUrls.length).toBe(countBeforeSearch);

    // After 250ms debounce elapses, exactly one request with page=0 and q=bao+mat is dispatched
    await act(async () => {
      await vi.advanceTimersByTimeAsync(150);
    });
    await waitFor(() => {
      const searchCalls = requestedUrls.slice(countBeforeSearch);
      expect(searchCalls).toHaveLength(1);
      expect(searchCalls[0]).toContain('page=0');
      expect(searchCalls[0]).toContain('q=bao+mat');
    });
  });

  it('preserves active search query q during >5 list polling', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const sixPending = Array.from({ length: 6 }, (_, index) =>
      buildDoc({
        id: `doc-q-${index}`,
        originalName: `Chính sách ${index}.pdf`,
        status: 'PENDING',
        chunkCount: 0,
      }),
    );
    const listUrls: string[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.includes('/api/v1/documents?')) {
          listUrls.push(url);
        }
        return new Response(
          JSON.stringify({
            items: sixPending,
            page: 0,
            size: 100,
            totalElements: 6,
            totalPages: 1,
          }),
          { status: 200 },
        );
      }),
    );

    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    render(<DocumentsPage />);

    expect(await screen.findByText('Chính sách 0.pdf')).toBeInTheDocument();
    const searchInput = screen.getByPlaceholderText('Tìm theo tên tài liệu...');
    await user.type(searchInput, 'chinh sach');

    await act(async () => {
      await vi.advanceTimersByTimeAsync(300);
    });

    const countAfterSearch = listUrls.length;
    expect(listUrls[countAfterSearch - 1]).toContain('q=chinh+sach');

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2600);
    });

    expect(listUrls.length).toBeGreaterThan(countAfterSearch);
    expect(listUrls[listUrls.length - 1]).toContain('q=chinh+sach');
  });

  it('handles blocked pop-ups, preview API failures, superseding clicks, and unmount aborts cleanly', async () => {
    const docA = buildDoc({
      id: 'doc-preview-a',
      originalName: 'Tài liệu A.pdf',
    });
    const docB = buildDoc({
      id: 'doc-preview-b',
      originalName: 'Tài liệu B.pdf',
    });

    const openedWindows: Array<ReturnType<typeof createFakePreviewWindow>> = [];
    let blockPopup = true;
    const openSpy = vi.fn(() => {
      if (blockPopup) {
        return null;
      }
      const win = createFakePreviewWindow();
      openedWindows.push(win);
      return win as unknown as Window;
    });
    vi.stubGlobal('open', openSpy);
    const toastErrorSpy = vi.spyOn(toast, 'error').mockImplementation(() => '');

    let failPreviewA = false;
    let holdPreviewAPending = false;
    const pendingPreviewSignals: Array<AbortSignal | null | undefined> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith('/api/v1/documents/doc-preview-a/preview-url')) {
        if (failPreviewA) {
          return new Response(
            JSON.stringify({ status: 500, detail: 'Không thể tạo liên kết xem trước.' }),
            { status: 500 },
          );
        }
        if (holdPreviewAPending) {
          pendingPreviewSignals.push(init?.signal);
          return new Promise<Response>((_resolve, reject) => {
            init?.signal?.addEventListener(
              'abort',
              () => reject(new DOMException('The operation was aborted.', 'AbortError')),
              { once: true },
            );
          });
        }
      }
      if (url.endsWith('/api/v1/documents/doc-preview-b/preview-url')) {
        return new Response(
          JSON.stringify({
            documentId: 'doc-preview-b',
            originalName: 'Tài liệu B.pdf',
            mimeType: 'application/pdf',
            fileExtension: 'pdf',
            currentVersion: 1,
            pageNumber: null,
            previewUrl: 'http://localhost:9000/signed/doc-preview-b.pdf',
            expiresAt: '2026-11-27T11:00:00Z',
          }),
          { status: 200 },
        );
      }
      return new Response(
        JSON.stringify({
          items: [docA, docB],
          page: 0,
          size: 100,
          totalElements: 2,
          totalPages: 1,
        }),
        { status: 200 },
      );
    });
    vi.stubGlobal('fetch', fetchMock);

    const user = userEvent.setup();
    const { unmount } = render(<DocumentsPage />);

    expect(await screen.findByText('Tài liệu A.pdf')).toBeInTheDocument();
    expect(screen.getByText('Tài liệu B.pdf')).toBeInTheDocument();

    const previewBtnA = screen.getByRole('button', { name: 'Xem trước Tài liệu A.pdf' });
    const previewBtnB = screen.getByRole('button', { name: 'Xem trước Tài liệu B.pdf' });

    // 1. Pop-up blocked: warn immediately and make 0 /preview-url API calls
    await user.click(previewBtnA);
    expect(openSpy).toHaveBeenCalledTimes(1);
    expect(openSpy).toHaveBeenLastCalledWith('', '_blank');
    expect(toastErrorSpy).toHaveBeenCalledWith(
      'Trình duyệt đã chặn cửa sổ xem trước. Vui lòng cho phép pop-up và thử lại.',
    );
    expect(
      fetchMock.mock.calls.some(([calledUrl]) => String(calledUrl).includes('/preview-url')),
    ).toBe(false);

    // 2. API failure: open blank tab synchronously with opener = null, then close on error
    toastErrorSpy.mockClear();
    blockPopup = false;
    failPreviewA = true;
    await user.click(previewBtnA);
    expect(openedWindows).toHaveLength(1);
    expect(openedWindows[0].opener).toBeNull();
    await waitFor(() => {
      expect(toastErrorSpy).toHaveBeenCalled();
      expect(openedWindows[0].close).toHaveBeenCalledTimes(1);
    });
    expect(openedWindows[0].location.replace).not.toHaveBeenCalled();

    // 3. Superseding click: clicking Doc B aborts pending Doc A and closes Doc A's blank tab
    toastErrorSpy.mockClear();
    failPreviewA = false;
    holdPreviewAPending = true;
    await user.click(previewBtnA);
    await waitFor(() => {
      expect(pendingPreviewSignals).toHaveLength(1);
    });
    const windowA = openedWindows[1];
    expect(windowA.opener).toBeNull();
    expect(windowA.close).not.toHaveBeenCalled();

    await user.click(previewBtnB);
    expect(pendingPreviewSignals[0]?.aborted).toBe(true);
    expect(windowA.close).toHaveBeenCalledTimes(1);
    expect(windowA.location.replace).not.toHaveBeenCalled();

    const windowB = openedWindows[2];
    expect(windowB.opener).toBeNull();
    await waitFor(() => {
      expect(windowB.location.replace).toHaveBeenCalledWith(
        'http://localhost:9000/signed/doc-preview-b.pdf',
      );
    });
    expect(windowB.close).not.toHaveBeenCalled();
    expect(toastErrorSpy).not.toHaveBeenCalled();

    // 4. Unmount while preview is pending: immediately aborts and closes blank tab
    await user.click(previewBtnA);
    await waitFor(() => {
      expect(pendingPreviewSignals).toHaveLength(2);
    });
    const windowC = openedWindows[3];
    expect(windowC.opener).toBeNull();
    expect(windowC.close).not.toHaveBeenCalled();

    unmount();
    expect(pendingPreviewSignals[1]?.aborted).toBe(true);
    expect(windowC.close).toHaveBeenCalledTimes(1);
    expect(windowC.location.replace).not.toHaveBeenCalled();
    expect(toastErrorSpy).not.toHaveBeenCalled();
  });

  it('caps page-0 rows at 100 and reveals pagination on 100 -> 101 optimistic upload', async () => {
    const initialDocs = Array.from({ length: 100 }, (_, index) =>
      buildDoc({
        id: `doc-${index + 1}`,
        originalName: `Tài liệu ${index + 1}.pdf`,
      }),
    );

    vi.stubGlobal(
      'fetch',
      vi.fn(async () =>
        new Response(
          JSON.stringify({
            items: initialDocs,
            page: 0,
            size: 100,
            totalElements: 100,
            totalPages: 1,
          }),
          { status: 200 },
        ),
      ),
    );

    const xhrCalls = installMockXhr(() => {});
    render(<DocumentsPage />);

    expect(await screen.findByText('Tài liệu 1.pdf')).toBeInTheDocument();
    expect(screen.getByText('Danh sách tài liệu (100)')).toBeInTheDocument();
    const tableRegion = screen.getByRole('region', { name: 'Danh sách tài liệu' });
    expect(tableRegion.querySelectorAll('tbody tr')).toHaveLength(100);
    expect(screen.queryByText(/Trang 1 \//i)).not.toBeInTheDocument();

    const fileInput = screen.getByLabelText('Chọn tệp tải lên');
    fireEvent.change(fileInput, {
      target: { files: [new File(['new-doc'], 'moi-nhat.pdf', { type: 'application/pdf' })] },
    });

    await waitFor(() => {
      expect(xhrCalls).toHaveLength(1);
    });

    act(() => {
      xhrCalls[0].respond(
        202,
        buildDoc({
          id: 'doc-101',
          originalName: 'moi-nhat.pdf',
          status: 'COMPLETED',
        }),
      );
    });

    await waitFor(() => {
      expect(screen.getByText('Danh sách tài liệu (101)')).toBeInTheDocument();
      expect(screen.getByText('Trang 1 / 2')).toBeInTheDocument();
    });

    const rows = tableRegion.querySelectorAll('tbody tr');
    expect(rows).toHaveLength(100);
    expect(within(rows[0] as HTMLElement).getByText('moi-nhat.pdf')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Sau' })).toBeEnabled();
  });

  it('updates totalElements and totalPages when uploading on page > 0 without prepending into page > 0 rows', async () => {
    const user = userEvent.setup();
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        const isPage1 = url.includes('page=1');
        return new Response(
          JSON.stringify({
            items: [
              buildDoc({
                id: isPage1 ? 'doc-p1-only' : 'doc-p0-only',
                originalName: isPage1 ? 'Trang2.pdf' : 'Trang1.pdf',
              }),
            ],
            page: isPage1 ? 1 : 0,
            size: 100,
            totalElements: 200,
            totalPages: 2,
          }),
          { status: 200 },
        );
      }),
    );

    const xhrCalls = installMockXhr(() => {});
    render(<DocumentsPage />);

    expect(await screen.findByText('Trang1.pdf')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Sau' }));

    expect(await screen.findByText('Trang2.pdf')).toBeInTheDocument();
    expect(screen.getByText('Trang 2 / 2')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Sau' })).toBeDisabled();

    const fileInput = screen.getByLabelText('Chọn tệp tải lên');
    fireEvent.change(fileInput, {
      target: {
        files: [new File(['p2-upload'], 'upload-khi-o-trang-2.pdf', { type: 'application/pdf' })],
      },
    });

    await waitFor(() => {
      expect(xhrCalls).toHaveLength(1);
    });

    act(() => {
      xhrCalls[0].respond(
        202,
        buildDoc({
          id: 'doc-201',
          originalName: 'upload-khi-o-trang-2.pdf',
          status: 'COMPLETED',
        }),
      );
    });

    await waitFor(() => {
      expect(screen.getByText('Danh sách tài liệu (201)')).toBeInTheDocument();
      expect(screen.getByText('Trang 2 / 3')).toBeInTheDocument();
    });

    const tableRegion = screen.getByRole('region', { name: 'Danh sách tài liệu' });
    expect(within(tableRegion).queryByText('upload-khi-o-trang-2.pdf')).not.toBeInTheDocument();
    expect(within(tableRegion).getByText('Trang2.pdf')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Sau' })).toBeEnabled();
  });

  it('hides pagination immediately when deleting across 101 -> 100 boundary', async () => {
    const user = userEvent.setup();
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input);
        if (url.endsWith('/api/v1/documents/doc-del') && init?.method === 'DELETE') {
          return new Response(null, { status: 204 });
        }
        return new Response(
          JSON.stringify({
            items: [buildDoc({ id: 'doc-del', originalName: 'Can xoa.pdf' })],
            page: 0,
            size: 100,
            totalElements: 101,
            totalPages: 2,
          }),
          { status: 200 },
        );
      }),
    );

    render(<DocumentsPage />);

    expect(await screen.findByText('Can xoa.pdf')).toBeInTheDocument();
    expect(screen.getByText('Trang 1 / 2')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Sau' })).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Xóa Can xoa.pdf' }));
    const deleteDialog = await screen.findByRole('dialog');
    await user.click(within(deleteDialog).getByRole('button', { name: 'Xóa vĩnh viễn' }));

    await waitFor(() => {
      expect(screen.queryByText('Can xoa.pdf')).not.toBeInTheDocument();
      expect(screen.getByText('Danh sách tài liệu (100)')).toBeInTheDocument();
    });
    expect(screen.queryByText(/Trang 1 \/ 2/i)).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Sau' })).not.toBeInTheDocument();
  });

  it('steps back to page 0 and clears pagination when page > 0 empties via 404 poll eviction', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    let hasEvicted = false;
    const requestedUrls: string[] = [];

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        requestedUrls.push(url);
        if (url.includes('/api/v1/documents/doc-p1-gone/status')) {
          hasEvicted = true;
          return new Response(
            JSON.stringify({ status: 404, errorCode: 'RESOURCE_NOT_FOUND', detail: 'Not found' }),
            { status: 404 },
          );
        }
        if (url.includes('page=1')) {
          return new Response(
            JSON.stringify({
              items: [
                buildDoc({
                  id: 'doc-p1-gone',
                  originalName: 'Sap bi xoa.pdf',
                  status: 'PENDING',
                  chunkCount: 0,
                }),
              ],
              page: 1,
              size: 100,
              totalElements: 101,
              totalPages: 2,
            }),
            { status: 200 },
          );
        }
        return new Response(
          JSON.stringify({
            items: [buildDoc({ id: 'doc-p0-ok', originalName: 'Trang 1 polling.pdf' })],
            page: 0,
            size: 100,
            totalElements: hasEvicted ? 100 : 101,
            totalPages: hasEvicted ? 1 : 2,
          }),
          { status: 200 },
        );
      }),
    );

    render(<DocumentsPage />);

    expect(await screen.findByText('Trang 1 polling.pdf')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Sau' }));

    expect(await screen.findByText('Sap bi xoa.pdf')).toBeInTheDocument();
    expect(screen.getByText('Trang 2 / 2')).toBeInTheDocument();

    const callsBeforePoll = requestedUrls.length;
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2550);
    });

    await waitFor(() => {
      expect(requestedUrls.slice(callsBeforePoll).some((u) => u.includes('page=0'))).toBe(true);
      expect(screen.queryByText('Sap bi xoa.pdf')).not.toBeInTheDocument();
      expect(screen.getByText('Trang 1 polling.pdf')).toBeInTheDocument();
      expect(screen.getByText('Danh sách tài liệu (100)')).toBeInTheDocument();
    });
    expect(screen.queryByText(/Trang \d+ \/ \d+/i)).not.toBeInTheDocument();
  });

  it('steps back to page 0 and clears pagination when page > 0 empties via edit filter-out', async () => {
    const user = userEvent.setup();
    let hasEdited = false;
    const requestedUrls: string[] = [];
    const editDoc = buildDoc({
      id: 'doc-p1-edit',
      originalName: 'Sua quyen.pdf',
      accessLevel: 'DEPARTMENT',
    });

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input);
        requestedUrls.push(url);
        if (url.endsWith('/api/v1/documents/doc-p1-edit') && init?.method === 'PATCH') {
          hasEdited = true;
          return new Response(
            JSON.stringify({
              ...editDoc,
              accessLevel: 'PUBLIC',
            }),
            { status: 200 },
          );
        }
        if (url.includes('page=1')) {
          return new Response(
            JSON.stringify({
              items: [editDoc],
              page: 1,
              size: 100,
              totalElements: 101,
              totalPages: 2,
            }),
            { status: 200 },
          );
        }
        return new Response(
          JSON.stringify({
            items: [
              buildDoc({
                id: 'doc-p0-dept',
                originalName: 'Tai lieu phong ban.pdf',
                accessLevel: 'DEPARTMENT',
              }),
            ],
            page: 0,
            size: 100,
            totalElements: hasEdited ? 100 : 101,
            totalPages: hasEdited ? 1 : 2,
          }),
          { status: 200 },
        );
      }),
    );

    render(<DocumentsPage />);

    expect(await screen.findByText('Tai lieu phong ban.pdf')).toBeInTheDocument();
    await user.selectOptions(screen.getByLabelText('Lọc theo mức quyền'), 'DEPARTMENT');
    await user.click(screen.getByRole('button', { name: 'Sau' }));

    expect(await screen.findByText('Sua quyen.pdf')).toBeInTheDocument();
    expect(screen.getByText('Trang 2 / 2')).toBeInTheDocument();

    const callsBeforeEdit = requestedUrls.length;
    await user.click(screen.getByRole('button', { name: 'Sửa thông tin Sua quyen.pdf' }));
    const editDialog = await screen.findByRole('dialog');
    await user.selectOptions(within(editDialog).getByLabelText('Mức quyền truy cập'), 'PUBLIC');
    await user.click(within(editDialog).getByRole('button', { name: 'Lưu thay đổi' }));

    await waitFor(() => {
      expect(
        requestedUrls
          .slice(callsBeforeEdit)
          .some((u) => u.includes('page=0') && u.includes('accessLevel=DEPARTMENT')),
      ).toBe(true);
      expect(screen.queryByText('Sua quyen.pdf')).not.toBeInTheDocument();
      expect(screen.getByText('Tai lieu phong ban.pdf')).toBeInTheDocument();
      expect(screen.getByText('Danh sách tài liệu (100)')).toBeInTheDocument();
    });
    expect(screen.queryByText(/Trang \d+ \/ \d+/i)).not.toBeInTheDocument();
  });
});
