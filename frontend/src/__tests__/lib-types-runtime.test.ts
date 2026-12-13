import { describe, expect, it } from 'vitest';
import { getUtf8ByteLength } from '@/lib/types/admin';
import {
  canMutateDocument,
  formatFileSize,
  MAX_DOCUMENT_SIZE_BYTES,
  normalizeVietnameseSearch,
  validateDocumentFile,
} from '@/lib/types/documents';
import {
  ApiError,
  formatApiErrorMessage,
  parseApiErrorResponse,
  parseProblemDetailPayload,
} from '@/lib/types/problem';

describe('src/lib/types/problem.ts runtime helpers', () => {
  it('constructs ApiError with defaults and tracks explicit errorCode', () => {
    const defaultErr = new ApiError({ status: 500 });
    expect(defaultErr.name).toBe('ApiError');
    expect(defaultErr.status).toBe(500);
    expect(defaultErr.title).toBe('Request Failed');
    expect(defaultErr.detail).toBe('Request failed with status 500');
    expect(defaultErr.errorCode).toBe('REQUEST_ERROR');
    expect(defaultErr.hasExplicitErrorCode).toBe(false);
    expect(defaultErr.retryAfterSeconds).toBeUndefined();

    const titledErr = new ApiError({
      status: 502,
      title: 'Bad Gateway',
      errorCode: '   ',
    });
    expect(titledErr.detail).toBe('Bad Gateway');
    expect(titledErr.errorCode).toBe('REQUEST_ERROR');
    expect(titledErr.hasExplicitErrorCode).toBe(false);

    const explicitErr = new ApiError({
      status: 400,
      title: 'Bad Request',
      detail: 'Raw detail',
      errorCode: ' REQUEST_ERROR ',
      retryAfterSeconds: 12,
    });
    expect(explicitErr.errorCode).toBe('REQUEST_ERROR');
    expect(explicitErr.hasExplicitErrorCode).toBe(true);
    expect(explicitErr.retryAfterSeconds).toBe(12);
  });

  it('maps all 27 backend error codes to Vietnamese and handles fallbacks', () => {
    const mappedCodes: Array<[string, string]> = [
      ['INVALID_CREDENTIALS', 'Email hoặc mật khẩu không chính xác.'],
      [
        'ACCOUNT_DISABLED',
        'Tài khoản của bạn đã bị vô hiệu hóa. Vui lòng liên hệ quản trị viên.',
      ],
      [
        'AUTH_STATE_STORE_UNAVAILABLE',
        'Dịch vụ xác thực tạm thời gián đoạn. Vui lòng thử lại sau.',
      ],
      ['RATE_LIMIT_EXCEEDED', 'Bạn thao tác quá nhanh. Vui lòng thử lại sau ít phút.'],
      ['ACCESS_DENIED', 'Bạn không có quyền thực hiện thao tác này.'],
      ['DOCUMENT_ACCESS_DENIED', 'Bạn không có quyền thực hiện thao tác này.'],
      ['DUPLICATE_EMAIL', 'Email này đã được sử dụng cho một tài khoản khác.'],
      ['DUPLICATE_DEPARTMENT_CODE', 'Mã phòng ban này đã tồn tại trong hệ thống.'],
      [
        'DEPARTMENT_IN_USE',
        'Không thể xóa phòng ban đang có nhân sự hoặc tài liệu trực thuộc.',
      ],
      [
        'ADMIN_SELF_MODIFICATION_FORBIDDEN',
        'Quản trị viên không thể tự vô hiệu hóa hoặc tự hạ quyền tài khoản của chính mình.',
      ],
      [
        'LAST_ACTIVE_ADMIN',
        'Không thể khóa hoặc hạ quyền tài khoản SYSTEM_ADMIN đang hoạt động cuối cùng.',
      ],
      ['REFRESH_TOKEN_REUSED', 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.'],
      ['TOKEN_REVOKED', 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.'],
      ['TOKEN_EXPIRED', 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.'],
      ['INVALID_TOKEN', 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.'],
      ['AUTHENTICATION_REQUIRED', 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.'],
      [
        'RATE_LIMIT_STORE_UNAVAILABLE',
        'Dịch vụ kiểm soát lưu lượng tạm thời gián đoạn. Vui lòng thử lại sau.',
      ],
      [
        'STORAGE_UNAVAILABLE',
        'Dịch vụ lưu trữ tài liệu tạm thời gián đoạn. Vui lòng thử lại sau.',
      ],
      [
        'LLM_PROVIDER_UNAVAILABLE',
        'Dịch vụ mô hình ngôn ngữ AI tạm thời gián đoạn. Vui lòng thử lại sau.',
      ],
      ['INTERNAL_ERROR', 'Đã xảy ra lỗi hệ thống ngoài dự kiến. Vui lòng thử lại sau.'],
      [
        'INVALID_DOCUMENT_REQUEST',
        'Yêu cầu tài liệu không hợp lệ. Vui lòng kiểm tra lại thông tin tải lên.',
      ],
      [
        'INVALID_CHAT_REQUEST',
        'Yêu cầu truy vấn không hợp lệ. Vui lòng kiểm tra lại câu hỏi hoặc phạm vi tìm kiếm.',
      ],
      [
        'INVALID_ADMIN_REQUEST',
        'Yêu cầu quản trị không hợp lệ. Vui lòng kiểm tra lại tham số hoặc bộ lọc.',
      ],
      [
        'VALIDATION_ERROR',
        'Dữ liệu gửi lên không hợp lệ. Vui lòng kiểm tra lại các trường thông tin.',
      ],
      ['MALFORMED_JSON_REQUEST', 'Định dạng dữ liệu yêu cầu không hợp lệ.'],
      ['REQUEST_ERROR', 'Yêu cầu không hợp lệ hoặc không thể xử lý.'],
      ['RESOURCE_NOT_FOUND', 'Không tìm thấy dữ liệu được yêu cầu.'],
    ];

    expect(mappedCodes).toHaveLength(27);
    for (const [errorCode, expected] of mappedCodes) {
      const formatted = formatApiErrorMessage(
        new ApiError({ status: 400, errorCode, detail: 'Raw English backend detail' }),
      );
      expect(formatted).toBe(expected);
      expect(formatted).not.toBe('Raw English backend detail');
    }

    expect(
      formatApiErrorMessage(
        new ApiError({
          status: 429,
          errorCode: 'RATE_LIMIT_EXCEEDED',
          retryAfterSeconds: 45,
          detail: 'Too many requests',
        }),
      ),
    ).toBe('Bạn thao tác quá nhanh. Vui lòng thử lại sau 45 giây.');

    expect(
      formatApiErrorMessage(
        new ApiError({
          status: 418,
          errorCode: 'UNKNOWN_FUTURE_CODE',
          detail: 'Future backend detail',
        }),
      ),
    ).toBe('Future backend detail');

    expect(
      formatApiErrorMessage(
        new ApiError({
          status: 503,
          detail: 'Synthetic fallback detail',
        }),
      ),
    ).toBe('Synthetic fallback detail');

    expect(formatApiErrorMessage(new Error('Network down'))).toBe('Network down');
    expect(formatApiErrorMessage(new Error(''))).toBe('Không thể kết nối tới máy chủ DocuMind AI.');
    expect(formatApiErrorMessage(null)).toBe('Không thể kết nối tới máy chủ DocuMind AI.');
    expect(formatApiErrorMessage('oops')).toBe('Không thể kết nối tới máy chủ DocuMind AI.');
  });

  it('parses ProblemDetail payloads, Retry-After headers, and Response errors safely', async () => {
    const withPayloadRetry = parseProblemDetailPayload(
      429,
      JSON.stringify({
        status: 429,
        title: 'Too Many Requests',
        detail: 'Slow down',
        errorCode: 'RATE_LIMIT_EXCEEDED',
        retryAfterSeconds: 18,
      }),
      '60',
    );
    expect(withPayloadRetry.status).toBe(429);
    expect(withPayloadRetry.errorCode).toBe('RATE_LIMIT_EXCEEDED');
    expect(withPayloadRetry.retryAfterSeconds).toBe(18);
    expect(withPayloadRetry.hasExplicitErrorCode).toBe(true);

    const withNumericHeader = parseProblemDetailPayload(429, '', ' 25 ');
    expect(withNumericHeader.errorCode).toBe('REQUEST_ERROR');
    expect(withNumericHeader.hasExplicitErrorCode).toBe(false);
    expect(withNumericHeader.retryAfterSeconds).toBe(25);
    expect(withNumericHeader.detail).toBe('Request failed with status 429');

    const withMalformedAndDateHeader = parseProblemDetailPayload(
      503,
      '{not-json',
      'Wed, 21 Oct 2026 07:28:00 GMT',
    );
    expect(withMalformedAndDateHeader.status).toBe(503);
    expect(withMalformedAndDateHeader.retryAfterSeconds).toBeUndefined();
    expect(withMalformedAndDateHeader.hasExplicitErrorCode).toBe(false);

    const okErrorResp = new Response(
      JSON.stringify({
        status: 503,
        title: 'Service Unavailable',
        detail: 'Storage down',
        errorCode: 'STORAGE_UNAVAILABLE',
      }),
      { status: 503, headers: { 'Retry-After': '15' } },
    );
    const parsedResp = await parseApiErrorResponse(okErrorResp);
    expect(parsedResp.errorCode).toBe('STORAGE_UNAVAILABLE');
    expect(parsedResp.retryAfterSeconds).toBe(15);
    expect(formatApiErrorMessage(parsedResp)).toBe(
      'Dịch vụ lưu trữ tài liệu tạm thời gián đoạn. Vui lòng thử lại sau.',
    );

    const unreadableResp = {
      status: 500,
      headers: new Headers(),
      text: () => Promise.reject(new Error('stream broken')),
    } as unknown as Response;
    const parsedUnreadable = await parseApiErrorResponse(unreadableResp);
    expect(parsedUnreadable.status).toBe(500);
    expect(parsedUnreadable.hasExplicitErrorCode).toBe(false);
    expect(parsedUnreadable.detail).toBe('Request failed with status 500');
  });
});

describe('src/lib/types/documents.ts runtime helpers', () => {
  it('validates allowed extensions, file stem, max length, empty size, and 50 MiB limit', () => {
    expect(validateDocumentFile(new File(['ok'], 'Policy.PDF'))).toBeNull();
    expect(validateDocumentFile(new File(['ok'], 'guide.docx'))).toBeNull();
    expect(validateDocumentFile(new File(['ok'], 'notes.txt'))).toBeNull();
    expect(validateDocumentFile(new File(['ok'], 'readme.md'))).toBeNull();
    expect(validateDocumentFile(new File(['ok'], `${'a'.repeat(251)}.pdf`))).toBeNull();

    expect(validateDocumentFile(new File(['ok'], 'script.exe'))).toBe(
      'Chỉ hỗ trợ tệp .pdf, .docx, .txt hoặc .md.',
    );
    expect(validateDocumentFile(new File(['ok'], '.pdf'))).toBe(
      'Tên tệp phải có nội dung trước phần mở rộng.',
    );
    expect(validateDocumentFile(new File(['ok'], '...pdf'))).toBe(
      'Tên tệp phải có nội dung trước phần mở rộng.',
    );
    expect(validateDocumentFile(new File(['ok'], `${'a'.repeat(252)}.pdf`))).toBe(
      'Tên tệp không được vượt quá 255 ký tự.',
    );
    expect(validateDocumentFile(new File([], 'empty.pdf'))).toBe(
      'Tệp rỗng (0 byte) không thể tải lên.',
    );

    const exactLimitFile = new File(['x'], 'max.pdf');
    Object.defineProperty(exactLimitFile, 'size', { value: MAX_DOCUMENT_SIZE_BYTES });
    expect(validateDocumentFile(exactLimitFile)).toBeNull();

    const oversizedFile = new File(['x'], 'too-big.pdf');
    Object.defineProperty(oversizedFile, 'size', { value: MAX_DOCUMENT_SIZE_BYTES + 1 });
    expect(validateDocumentFile(oversizedFile)).toBe('Tệp vượt quá giới hạn tối đa 50 MB.');
  });

  it('normalizes Vietnamese search strings, formats file sizes, and evaluates mutation RBAC', () => {
    expect(normalizeVietnameseSearch('  Quy trình Nghỉ Phép & Đào Tạo đinh mức ĐẦU VÀO  ')).toBe(
      'quy trinh nghi phep & dao tao dinh muc dau vao',
    );

    expect(formatFileSize(Number.NaN)).toBe('0 B');
    expect(formatFileSize(-10)).toBe('0 B');
    expect(formatFileSize(0)).toBe('0 B');
    expect(formatFileSize(512.4)).toBe('512 B');
    expect(formatFileSize(1536)).toBe('1.5 KB');
    expect(formatFileSize(10240)).toBe('10 KB');
    expect(formatFileSize(1.5 * 1024 * 1024)).toBe('1.50 MB');
    expect(formatFileSize(12.5 * 1024 * 1024)).toBe('12.5 MB');

    const doc = { departmentId: 'dept-hr' };
    expect(canMutateDocument(doc, null)).toBe(false);
    expect(canMutateDocument(doc, { role: 'SYSTEM_ADMIN', departmentId: null })).toBe(true);
    expect(canMutateDocument(doc, { role: 'DEPARTMENT_MANAGER', departmentId: 'dept-hr' })).toBe(
      true,
    );
    expect(canMutateDocument(doc, { role: 'DEPARTMENT_MANAGER', departmentId: 'dept-it' })).toBe(
      false,
    );
    expect(canMutateDocument(doc, { role: 'DEPARTMENT_MANAGER', departmentId: null })).toBe(false);
    expect(canMutateDocument(doc, { role: 'STANDARD_EMPLOYEE', departmentId: 'dept-hr' })).toBe(
      false,
    );
  });
});

describe('src/lib/types/admin.ts runtime helpers', () => {
  it('computes UTF-8 byte lengths for ASCII, Vietnamese diacritics, and emoji', () => {
    expect(getUtf8ByteLength('abc')).toBe(3);
    expect(getUtf8ByteLength('á')).toBe(2);
    expect(getUtf8ByteLength('Việt')).toBe(6);
    expect(getUtf8ByteLength('🔐')).toBe(4);
  });
});
