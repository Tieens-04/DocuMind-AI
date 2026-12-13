export interface ProblemDetail {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  instance?: string;
  errorCode?: string;
  retryAfterSeconds?: number;
}

export class ApiError extends Error {
  readonly status: number;
  readonly errorCode: string;
  readonly hasExplicitErrorCode: boolean;
  readonly title: string;
  readonly detail: string;
  readonly retryAfterSeconds?: number;

  constructor(params: {
    status: number;
    errorCode?: string;
    title?: string;
    detail?: string;
    retryAfterSeconds?: number;
  }) {
    const detail = params.detail || params.title || `Request failed with status ${params.status}`;
    const trimmedCode = params.errorCode?.trim();
    super(detail);
    this.name = 'ApiError';
    this.status = params.status;
    this.hasExplicitErrorCode = Boolean(trimmedCode);
    this.errorCode = trimmedCode || 'REQUEST_ERROR';
    this.title = params.title || 'Request Failed';
    this.detail = detail;
    this.retryAfterSeconds = params.retryAfterSeconds;
  }
}

export function formatApiErrorMessage(error: unknown): string {
  if (error instanceof ApiError) {
    switch (error.errorCode) {
      case 'INVALID_CREDENTIALS':
        return 'Email hoặc mật khẩu không chính xác.';
      case 'ACCOUNT_DISABLED':
        return 'Tài khoản của bạn đã bị vô hiệu hóa. Vui lòng liên hệ quản trị viên.';
      case 'AUTH_STATE_STORE_UNAVAILABLE':
        return 'Dịch vụ xác thực tạm thời gián đoạn. Vui lòng thử lại sau.';
      case 'RATE_LIMIT_EXCEEDED':
        return error.retryAfterSeconds
          ? `Bạn thao tác quá nhanh. Vui lòng thử lại sau ${error.retryAfterSeconds} giây.`
          : 'Bạn thao tác quá nhanh. Vui lòng thử lại sau ít phút.';
      case 'ACCESS_DENIED':
      case 'DOCUMENT_ACCESS_DENIED':
        return 'Bạn không có quyền thực hiện thao tác này.';
      case 'DUPLICATE_EMAIL':
        return 'Email này đã được sử dụng cho một tài khoản khác.';
      case 'DUPLICATE_DEPARTMENT_CODE':
        return 'Mã phòng ban này đã tồn tại trong hệ thống.';
      case 'DEPARTMENT_IN_USE':
        return 'Không thể xóa phòng ban đang có nhân sự hoặc tài liệu trực thuộc.';
      case 'ADMIN_SELF_MODIFICATION_FORBIDDEN':
        return 'Quản trị viên không thể tự vô hiệu hóa hoặc tự hạ quyền tài khoản của chính mình.';
      case 'LAST_ACTIVE_ADMIN':
        return 'Không thể khóa hoặc hạ quyền tài khoản SYSTEM_ADMIN đang hoạt động cuối cùng.';
      case 'REFRESH_TOKEN_REUSED':
      case 'TOKEN_REVOKED':
      case 'TOKEN_EXPIRED':
      case 'INVALID_TOKEN':
      case 'AUTHENTICATION_REQUIRED':
        return 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.';
      case 'RATE_LIMIT_STORE_UNAVAILABLE':
        return 'Dịch vụ kiểm soát lưu lượng tạm thời gián đoạn. Vui lòng thử lại sau.';
      case 'STORAGE_UNAVAILABLE':
        return 'Dịch vụ lưu trữ tài liệu tạm thời gián đoạn. Vui lòng thử lại sau.';
      case 'LLM_PROVIDER_UNAVAILABLE':
        return 'Dịch vụ mô hình ngôn ngữ AI tạm thời gián đoạn. Vui lòng thử lại sau.';
      case 'INTERNAL_ERROR':
        return 'Đã xảy ra lỗi hệ thống ngoài dự kiến. Vui lòng thử lại sau.';
      case 'INVALID_DOCUMENT_REQUEST':
        return 'Yêu cầu tài liệu không hợp lệ. Vui lòng kiểm tra lại thông tin tải lên.';
      case 'INVALID_CHAT_REQUEST':
        return 'Yêu cầu truy vấn không hợp lệ. Vui lòng kiểm tra lại câu hỏi hoặc phạm vi tìm kiếm.';
      case 'INVALID_ADMIN_REQUEST':
        return 'Yêu cầu quản trị không hợp lệ. Vui lòng kiểm tra lại tham số hoặc bộ lọc.';
      case 'VALIDATION_ERROR':
        return 'Dữ liệu gửi lên không hợp lệ. Vui lòng kiểm tra lại các trường thông tin.';
      case 'MALFORMED_JSON_REQUEST':
        return 'Định dạng dữ liệu yêu cầu không hợp lệ.';
      case 'REQUEST_ERROR':
        return error.hasExplicitErrorCode
          ? 'Yêu cầu không hợp lệ hoặc không thể xử lý.'
          : error.detail;
      case 'RESOURCE_NOT_FOUND':
        return 'Không tìm thấy dữ liệu được yêu cầu.';
      default:
        return error.detail;
    }
  }
  if (error instanceof Error && error.message) {
    return error.message;
  }
  return 'Không thể kết nối tới máy chủ DocuMind AI.';
}

export function parseProblemDetailPayload(
  status: number,
  bodyText: string,
  retryAfterHeader: string | null,
): ApiError {
  let payload: ProblemDetail | null = null;
  try {
    if (bodyText) {
      payload = JSON.parse(bodyText) as ProblemDetail;
    }
  } catch {
    payload = null;
  }

  const retryAfterSeconds =
    payload?.retryAfterSeconds ??
    (retryAfterHeader && /^\d+$/.test(retryAfterHeader.trim())
      ? Number(retryAfterHeader.trim())
      : undefined);

  return new ApiError({
    status,
    errorCode: payload?.errorCode,
    title: payload?.title,
    detail: payload?.detail,
    retryAfterSeconds,
  });
}

export async function parseApiErrorResponse(response: Response): Promise<ApiError> {
  const text = await response.text().catch(() => '');
  return parseProblemDetailPayload(
    response.status,
    text,
    response.headers.get('Retry-After'),
  );
}
