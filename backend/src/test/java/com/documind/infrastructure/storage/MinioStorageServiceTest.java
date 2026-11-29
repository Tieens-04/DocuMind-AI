package com.documind.infrastructure.storage;

import com.documind.exception.DocumentStorageException;
import com.documind.exception.DocumentTooLargeException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MinioStorageServiceTest {

    private S3Client s3Client;
    private StorageProperties storageProperties;
    private MinioStorageService minioStorageService;

    @BeforeEach
    void setUp() {
        s3Client = mock(S3Client.class);
        storageProperties = new StorageProperties(
            "http://localhost:9000",
            "documind_minio",
            "documind_minio_secret",
            "documind-documents",
            "us-east-1",
            Duration.ofSeconds(60),
            Duration.ofMinutes(15)
        );
        minioStorageService = new MinioStorageService(s3Client, storageProperties);
    }

    @Test
    void storagePropertiesDefaultsUploadTimeoutAndPresignedExpiryWhenNullOrFiveArg() {
        var fiveArg = new StorageProperties("http://localhost:9000", "ak", "sk", "documind-documents", "us-east-1");
        assertThat(fiveArg.uploadTimeout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(fiveArg.presignedExpiry()).isEqualTo(Duration.ofMinutes(15));

        var sevenArgWithNulls = new StorageProperties(
            "http://localhost:9000", "ak", "sk", "documind-documents", "us-east-1", null, null
        );
        assertThat(sevenArgWithNulls.uploadTimeout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(sevenArgWithNulls.presignedExpiry()).isEqualTo(Duration.ofMinutes(15));
        assertThat(minioStorageService.presignedExpiry()).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void buildStorageKeyFormatsExpectedPath() {
        UUID deptId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID uploadId = UUID.fromString("22222222-2222-2222-2222-222222222222");

        String key = minioStorageService.buildStorageKey(deptId, uploadId, 1, "quy_che.pdf");

        assertThat(key).isEqualTo("departments/" + deptId + "/" + uploadId + "/v1/quy_che.pdf");
    }

    @Test
    void uploadStreamSendsPutObjectWithBucketContentTypeLengthAnd60SecondOverrideTimeouts() throws IOException {
        byte[] content = "PDF-DATA".getBytes(StandardCharsets.UTF_8);
        String storageKey = "departments/dept-1/upload-1/v1/quy_che.pdf";
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
            .thenReturn(PutObjectResponse.builder().eTag("\"etag-1\"").build());

        minioStorageService.uploadStream(
            storageKey,
            new ByteArrayInputStream(content),
            content.length,
            "application/pdf"
        );

        ArgumentCaptor<PutObjectRequest> requestCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<RequestBody> bodyCaptor = ArgumentCaptor.forClass(RequestBody.class);
        verify(s3Client).putObject(requestCaptor.capture(), bodyCaptor.capture());

        PutObjectRequest request = requestCaptor.getValue();
        assertThat(request.bucket()).isEqualTo("documind-documents");
        assertThat(request.key()).isEqualTo(storageKey);
        assertThat(request.contentType()).isEqualTo("application/pdf");
        assertThat(request.contentLength()).isEqualTo((long) content.length);
        assertThat(request.overrideConfiguration()).isPresent();
        assertThat(request.overrideConfiguration().orElseThrow().apiCallTimeout())
            .contains(Duration.ofSeconds(60));
        assertThat(request.overrideConfiguration().orElseThrow().apiCallAttemptTimeout())
            .contains(Duration.ofSeconds(60));

        RequestBody body = bodyCaptor.getValue();
        assertThat(body.optionalContentLength()).contains((long) content.length);
        try (InputStream bodyStream = body.contentStreamProvider().newStream()) {
            assertThat(bodyStream.readAllBytes()).isEqualTo(content);
        }
    }

    @Test
    void uploadStreamWrapsSdkExceptionInDocumentStorageException() {
        SdkClientException sdkFailure = SdkClientException.create("Connection refused");
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
            .thenThrow(sdkFailure);

        assertThatThrownBy(() -> minioStorageService.uploadStream(
            "departments/dept-1/upload-1/v1/quy_che.pdf",
            new ByteArrayInputStream(new byte[]{1, 2, 3}),
            3L,
            "application/pdf"
        ))
            .isInstanceOf(DocumentStorageException.class)
            .hasCause(sdkFailure);
    }

    @Test
    void uploadStreamUnwrapsDocumentTooLargeExceptionFromSdkExceptionCauseChain() {
        DocumentTooLargeException tooLarge = new DocumentTooLargeException(10L, "Too large");
        SdkClientException wrappedBySdk = SdkClientException.create("Unable to execute HTTP request", tooLarge);
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
            .thenThrow(wrappedBySdk);

        assertThatThrownBy(() -> minioStorageService.uploadStream(
            "departments/dept-1/upload-1/v1/oversized.pdf",
            new ByteArrayInputStream(new byte[]{1, 2, 3}),
            3L,
            "application/pdf"
        ))
            .isSameAs(tooLarge);
    }

    @Test
    void buildInlineContentDispositionSanitizesControlCharsAndPreservesPageFragment() {
        String disposition = MinioStorageService.buildInlineContentDisposition("Quy chế \"nhân sự\"\r\n2026.pdf");
        assertThat(disposition)
            .startsWith("inline; filename=\"")
            .doesNotContain("\r")
            .doesNotContain("\n");

        int firstQuote = disposition.indexOf('"');
        int secondQuote = disposition.indexOf('"', firstQuote + 1);
        assertThat(secondQuote).isGreaterThan(firstQuote);
        String asciiFallback = disposition.substring(firstQuote + 1, secondQuote);
        assertThat(asciiFallback)
            .isNotBlank()
            .matches("[\\x20-\\x7E]+")
            .doesNotContain("\"")
            .doesNotContain("\\");

        assertThat(MinioStorageService.appendPageFragment(null, 2)).isNull();
        assertThat(MinioStorageService.appendPageFragment("   ", 2)).isNull();
        assertThat(MinioStorageService.appendPageFragment("http://localhost:8081/api/v1/documents/1/content?token=t", null))
            .isEqualTo("http://localhost:8081/api/v1/documents/1/content?token=t");
        assertThat(MinioStorageService.appendPageFragment("http://localhost:8081/api/v1/documents/1/content?token=t", 3))
            .isEqualTo("http://localhost:8081/api/v1/documents/1/content?token=t#page=3");
    }

    @Test
    void openStreamReturnsResponseInputStreamAndWrapsSdkException() {
        String storageKey = "departments/dept-1/upload-1/v1/quy_che.pdf";
        ResponseInputStream<GetObjectResponse> expectedStream = new ResponseInputStream<>(
            GetObjectResponse.builder().contentLength(4L).build(),
            AbortableInputStream.create(new ByteArrayInputStream(new byte[]{1, 2, 3, 4}))
        );
        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(expectedStream);

        ResponseInputStream<GetObjectResponse> actual = minioStorageService.openStream(storageKey);

        assertThat(actual).isSameAs(expectedStream);
        ArgumentCaptor<GetObjectRequest> captor = ArgumentCaptor.forClass(GetObjectRequest.class);
        verify(s3Client).getObject(captor.capture());
        assertThat(captor.getValue().bucket()).isEqualTo("documind-documents");
        assertThat(captor.getValue().key()).isEqualTo(storageKey);

        SdkClientException sdkFailure = SdkClientException.create("Read timeout");
        when(s3Client.getObject(any(GetObjectRequest.class))).thenThrow(sdkFailure);
        assertThatThrownBy(() -> minioStorageService.openStream(storageKey))
            .isInstanceOf(DocumentStorageException.class)
            .hasCause(sdkFailure);
    }

    @Test
    void deleteObjectQuietlySwallowsSdkExceptionWhileDeleteObjectWrapsIt() {
        String storageKey = "departments/dept-1/upload-1/v1/orphan.pdf";
        SdkClientException sdkFailure = SdkClientException.create("S3 unreachable");
        when(s3Client.deleteObject(any(DeleteObjectRequest.class))).thenThrow(sdkFailure);

        assertThatCode(() -> minioStorageService.deleteObjectQuietly(storageKey))
            .doesNotThrowAnyException();

        assertThatThrownBy(() -> minioStorageService.deleteObject(storageKey))
            .isInstanceOf(DocumentStorageException.class)
            .hasCause(sdkFailure);

        when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
            .thenReturn(DeleteObjectResponse.builder().build());
        assertThatCode(() -> minioStorageService.deleteObject(storageKey))
            .doesNotThrowAnyException();
    }

    @Test
    void coversStorageKeyValidationByteRangeBranchesQuietNullsAndDomainErrorUnwrapping() throws Exception {
        UUID deptId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID uploadId = UUID.fromString("22222222-2222-2222-2222-222222222222");

        assertThatThrownBy(() -> minioStorageService.buildStorageKey(deptId, uploadId, 0, "file.pdf"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> minioStorageService.buildStorageKey(deptId, uploadId, 1, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> minioStorageService.buildStorageKey(deptId, uploadId, 1, "   "))
            .isInstanceOf(IllegalArgumentException.class);

        minioStorageService.deleteObjectQuietly(null);
        minioStorageService.deleteObjectQuietly("   ");

        assertThat(MinioStorageService.buildInlineContentDisposition(null))
            .contains("filename=\"document\"");
        assertThat(MinioStorageService.buildInlineContentDisposition("\r\n\t"))
            .contains("filename=\"document\"");

        String storageKey = "departments/dept-1/upload-1/v1/range.pdf";
        ResponseInputStream<GetObjectResponse> rangeStream1 = new ResponseInputStream<>(
            GetObjectResponse.builder().contentLength(2L).build(),
            AbortableInputStream.create(new ByteArrayInputStream(new byte[]{1, 2}))
        );
        ResponseInputStream<GetObjectResponse> rangeStream2 = new ResponseInputStream<>(
            GetObjectResponse.builder().contentLength(2L).build(),
            AbortableInputStream.create(new ByteArrayInputStream(new byte[]{1, 2}))
        );
        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(rangeStream1, rangeStream2);

        try (var s1 = minioStorageService.openStream(storageKey, "   ");
             var s2 = minioStorageService.openStream(storageKey, " bytes=0-1 ")) {
            assertThat(s1.readAllBytes()).containsExactly(1, 2);
            assertThat(s2.readAllBytes()).containsExactly(1, 2);
        }

        ArgumentCaptor<GetObjectRequest> captor = ArgumentCaptor.forClass(GetObjectRequest.class);
        verify(s3Client, org.mockito.Mockito.times(2)).getObject(captor.capture());
        assertThat(captor.getAllValues().get(0).range()).isNull();
        assertThat(captor.getAllValues().get(1).range()).isEqualTo("bytes=0-1");

        var invalidReq = new com.documind.exception.InvalidDocumentRequestException("Empty stream");
        SdkClientException nested = SdkClientException.create("wrapper", new RuntimeException("mid", invalidReq));
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenThrow(nested);

        assertThatThrownBy(() -> minioStorageService.uploadStream(
            storageKey,
            new ByteArrayInputStream(new byte[]{1}),
            1L,
            "application/pdf"
        )).isSameAs(invalidReq);
    }
}
