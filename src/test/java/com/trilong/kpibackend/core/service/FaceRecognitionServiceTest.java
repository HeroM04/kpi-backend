package com.trilong.kpibackend.core.service;

import com.trilong.kpibackend.core.service.FaceRecognitionService.KetQuaSoMat;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.rekognition.RekognitionClient;
import software.amazon.awssdk.services.rekognition.model.*;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * So khuôn mặt: phải tách "không khớp" (chặn) khỏi "không so được" (cho qua).
 * 30/11/2026 tài khoản AWS bị khóa, mọi lời gọi lỗi UnrecognizedClientException,
 * máy chủ coi là không khớp → cả công ty không chấm công vào được.
 */
class FaceRecognitionServiceTest {

    private final RekognitionClient aws = mock(RekognitionClient.class);
    private final FaceRecognitionService service = new FaceRecognitionService(aws);

    @TempDir Path thuMuc;
    private String daiDien;
    private String chamCong;

    @BeforeEach
    void chuanBi() throws Exception {
        ReflectionTestUtils.setField(service, "similarityThreshold", 60.0f);
        daiDien = Files.write(thuMuc.resolve("dai-dien.jpg"), new byte[]{1, 2, 3}).toUri().toString();
        chamCong = Files.write(thuMuc.resolve("cham-cong.jpg"), new byte[]{4, 5, 6}).toUri().toString();
    }

    private static CompareFacesResponse traVe(Float... diem) {
        var khop = java.util.Arrays.stream(diem).map(d -> CompareFacesMatch.builder().similarity(d).build()).toList();
        return CompareFacesResponse.builder().faceMatches(khop).build();
    }

    @Test
    @DisplayName("Đúng người (trên ngưỡng) → KHỚP")
    void khop() {
        when(aws.compareFaces(any(CompareFacesRequest.class))).thenReturn(traVe(93.5f));
        assertThat(service.soKhuonMat(daiDien, chamCong)).isEqualTo(KetQuaSoMat.KHOP);
    }

    @Test
    @DisplayName("Khác người / dưới ngưỡng / ảnh không có mặt → KHÔNG KHỚP (vẫn chặn như cũ)")
    void khongKhop() {
        when(aws.compareFaces(any(CompareFacesRequest.class))).thenReturn(traVe());
        assertThat(service.soKhuonMat(daiDien, chamCong)).isEqualTo(KetQuaSoMat.KHONG_KHOP);

        when(aws.compareFaces(any(CompareFacesRequest.class))).thenReturn(traVe(41f));
        assertThat(service.soKhuonMat(daiDien, chamCong)).isEqualTo(KetQuaSoMat.KHONG_KHOP);

        when(aws.compareFaces(any(CompareFacesRequest.class)))
                .thenThrow(InvalidParameterException.builder().message("There are no faces in the image").build());
        assertThat(service.soKhuonMat(daiDien, chamCong)).isEqualTo(KetQuaSoMat.KHONG_KHOP);
    }

    @Test
    @DisplayName("Tài khoản AWS bị khóa (khóa truy cập không hợp lệ) → KHÔNG SO ĐƯỢC, không phải không khớp")
    void awsBiKhoa() {
        when(aws.compareFaces(any(CompareFacesRequest.class))).thenThrow(RekognitionException.builder()
                .message("The security token included in the request is invalid.")
                .statusCode(400)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("UnrecognizedClientException").build())
                .build());
        assertThat(service.soKhuonMat(daiDien, chamCong)).isEqualTo(KetQuaSoMat.KHONG_SO_DUOC);
    }

    @Test
    @DisplayName("Mất mạng tới AWS, hoặc không tải được ảnh → KHÔNG SO ĐƯỢC")
    void matMang() {
        when(aws.compareFaces(any(CompareFacesRequest.class)))
                .thenThrow(SdkClientException.create("Unable to execute HTTP request"));
        assertThat(service.soKhuonMat(daiDien, chamCong)).isEqualTo(KetQuaSoMat.KHONG_SO_DUOC);

        String khongCo = thuMuc.resolve("khong-co.jpg").toUri().toString();
        assertThat(service.soKhuonMat(khongCo, chamCong)).isEqualTo(KetQuaSoMat.KHONG_SO_DUOC);
        assertThat(service.soKhuonMat(null, chamCong)).isEqualTo(KetQuaSoMat.KHONG_SO_DUOC);
    }
}
