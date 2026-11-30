# 현재 자체 모델의 휴대폰 실행 가능성

**Fact / 2026-11-18:** 최신 선택 산출물은 `floor-expanded-motion-mac-v1/frozen-pipeline/model.pt`의 step9000, `motion-lab-tracked-image-rgb-fk-v2`다. 조회 시 실행 중인 `motion_lab` 학습 프로세스는 없었다. 이 문서는 재학습·앱 교체·장비 구매 없이 수행한 로컬 진단이다.

## 판정

**Intent:** 현재 3D 신경망의 크기는 휴대폰 적용을 검토할 만하다. 원본 연구 pipeline을 그대로 앱에 넣는 구성은 준비되지 않았다. Android 실행 성공·처리시간·발열은 아직 확인하지 못했다. 기존 정확도 평가에도 실패했으므로 배포 가능한 제품 모델이라고 판단하지 않는다.

## 이번에 직접 실행한 확인

| 항목 | 관측 결과 / 범위 |
| --- | --- |
| 자체 모델 | 299,361 parameter, FP32 parameter 1,197,444byte ≈ 1.20MB |
| checkpoint 파일 | 3,722,214byte. optimizer/RNG 등이 있어 inference weight 크기와 다름 |
| 실제 사용 입력 | 한 사람 RGB crop 96×96의9frame + IMAGE33 xy/confidence/mask + frame-valid + 시간 간격 |
| 입력 tensor 합 | 999,234byte. activation·영상 decode·외부 모델·runtime 메모리 제외 |
| 현재 출력 | root-relative17joint + rotation. 신체 고정 길이, 전역 이동은 이 모델의 출력 범위가 아님 |
| CPU 시험 | 현재 Mac arm64, PyTorch2.6.0, CPU2thread, TRAIN4window 순환. warmup5회·측정40회 |
| 원본 모델 실행 | 입력 검사·FK 포함9frame당 median2.926ms / p955.613ms. 모든 출력 finite |
| 원본 `torch.export` | 실패. tensor 값의 `.item()` 결과에 의존하는 Python 검증 분기가 첫 장애 |
| 분리한 계산부 | 입력 특징 계산·검증·FK를 graph 밖에 두고 기존 가중치/계산층 재사용. 고정 B1/T9 |
| 분리 계산부 export | `torch.export` 성공, `.pt2` 2,273,203byte. Android 실행 파일이 아님 |
| 출력 일치 | TRAIN4window에서 기존 rotation과 분리 eager/exported rotation의 최대 절대 차이0 |
| 분리 계산부 연산 | Conv/Linear 15,441,408MAC /9frame. norm·activation·FK·전처리 제외 |
| 휴대폰 | SDK의 adb로 연결 목록 조회: 기기0대. 실기기 benchmark 미수행 |

입력 변환을 분리해 export할 수 있다는 제한된 증거다. `.pte`/`.tflite`/Android runtime 변환과 지원 operator·backend·Kotlin 입력/FK 정합을 입증한 것은 아니다. 이번4window는 새로운 정확도 평가 세트도 아니다.
원본 bundle 파일 SHA는 시험 전후 동일했고 pipeline 로더가 기존 source/asset hash도 검사했다. 원래 모델·학습·평가 결과는 변경하지 않았다.

재현 명령:

```sh
PYTHONPATH=. .venv-motion/bin/python research/runs/mobile-preflight-2026-11-18-v1/probe.py
```

[진단 script](../../research/runs/mobile-preflight-2026-11-18-v1/probe.py), [보고서](../../research/runs/mobile-preflight-2026-11-18-v1/report.json), [export log](../../research/runs/mobile-preflight-2026-11-18-v1/export.log). Git 제외 연구 산출물이며 보고서 없이 수치만 재사용하지 않는다.

## 전체 처리에서 더 무거운 부분

현재 frozen frontend는 YOLOX-S 사람 검출 + RGB optical flow/LK/RANSAC + MediaPipe Heavy VIDEO/필요 시 IMAGE 재검출이다. 자체3D 모델은 이 앞단에서 만든 crop/IMAGE2D 입력을 받는다.

- MediaPipe Heavy `.task`: 30,664,242byte ≈30.66MB.
- YOLOX-S `.onnx`: 35,858,002byte ≈35.86MB.
- 자체 모델 weights를 더하면 약67.72MB의 모델 자산이다. 이는 다운로드/파일 크기이며 실제 메모리·APK 증가량 측정이 아니다. 앱은 이미 일부 MediaPipe 자산을 가지고 있다.
- frozen 설정은 global person 검출 refresh0.2초, RGB 추적, Full VIDEO가 아닌 Heavy VIDEO, 상황별 IMAGE 호출 최대3회다. 모든 frame이 같은 비용은 아니다.
- [기존 일반영상 실행 보고서](../../research/runs/floor-expanded-general-resolution-public-api-v1/report.json)에서300frame/30fps의10초 영상은1024×576 33.774초,640×360 31.801초였다. tracking+CPU3D 합계이며 렌더 제외다. 이번 재측정이 아니고, 원인별 profiling이나 휴대폰 시간 예측도 아니다.

## 권장 구성과 어려운 경우의 대안

**Intent:** 현재 모델 구조에서는 먼저 폰 내부 처리를 유지하고, 자체3D 계산부를 Android ExecuTorch CPU/XNNPACK 후보로 검증한다. PyTorch export/Android/XNNPACK 공식 경로가 있으나 이 모델의 backend lowering은 미시험이다. LiteRT 변환은 대안이며 둘을 동시에 제품에 넣지는 않는다. 변환 도구는 기존 환경에 없어 이번에는 설치하지 않았다.

```text
휴대폰 영상 decode
 → 사람 검출·추적·2D 관절 / 현재 관측·원래 시각 유지
 → RGB96×96 + 관절·mask·dt의9frame window
 → 자체3D 신경망 · 휴대폰 CPU부터 검증
 → 앱의 입력/출력 검증·회전/FK·누락 정책·window 합치기
 → 아바타 재생
 → 허용된 관절·시간 JSON만 운영 API/DB에 동기화

별도 Mac/GPU: 학습·독립 품질 검증 → 검증된 제품 모델만 앱 릴리스
```

1. **전체 속도가 부족한 폰:** 짧은 연습 구간부터 분석하고 순차 decode·bounded buffer·중간 저장·취소/재개를 적용한다. 촬영 후 분석을 먼저 지원한다.9frame window/stride4/중앙 우선 합치기와 hard reset·관측 마스크를 그대로 보존해 비교한다. 연구의 전체 cache를 모바일 메모리에 한꺼번에 올리지 않는다.
2. **전처리가 병목:** 사람 ROI·재검출 횟수·캐시를 profiling한다. Heavy→Full/다른 검출기·저해상도·낮은 표본율은 입력 분포가 달라지므로 실사 품질 비교와 필요시 재학습을 전제로 한다. 속도만 보고 frozen 전처리를 교체하지 않는다. 현재 모델 자체가 작아 양자화는 첫 해결책으로 삼지 않는다.
3. **서버 보조가 꼭 필요:** 기기에서2D 관절·신뢰도·시간을 추출하고 좌표 전용 모델을 별도로 검증/학습해 서버에서3D로 복원하는 대안을 검토한다. 현재 모델은 RGB도 필수라 관절 JSON만 보내 같은 가중치를 그대로 쓰는 설계는 불가능하다. 새2D 계약·서버 연산 실측·연결 끊김/대기 처리가 필요하며 GPU 필요 여부도 실측으로 정한다.
4. **RGB 기반 고품질 서버 추론:** 현재 원본 영상 미전송 정책과 다른 설계다. 메모리 처리만 해도 영상 전송 자체가 생긴다. 이번 권장안으로 채택하거나 구현하지 않았다.

## 속도와 별개인 제품 적용 조건

[기존 frozen 평가](floor-expanded-motion.md)의 새S8 primary 공통point 관절 오차276.0mm, floor 보조512.5mm 등으로 품질 목표를 실패했다. 이 기록은 이번 export/실행 검증으로 바뀌지 않는다. 연구 bundle은 `commercial_use_allowed=false`이고 현재 자료·가중치는 비상업 연구 전용으로 기록돼 있다. 서비스 배포 가능 모델로 전제하지 않는다.

후속 검증은 제품 배포와 분리된 로컬 연구용으로 수행한다. 연결된 보급/중급/상급 실제 기기에서 같은 영상·시간·전처리로 decode/검출/추적/자체3D/렌더를 분리 측정하고, p50/p95·전체 처리시간·peak PSS·발열 후 반복 성능·중단/재개를 확인해야 한다. `.pt2`를 성공한 Android 산출물로 표시하지 않는다.

## 근거와 환류

**Fact:** 연구의 핵심3D 계산은 작지만 전체 frontend는 별도다. 원본 export 실패와 분리 graph 성공, Android 미실행, 기존 품질 실패를 각각 기록했다. 앱·서버 런타임·의존성·운영 배포 변경은 없다.

- [모델 정의](../../research/motion_lab/tracked_motion_model.py), [FK](../../research/motion_lab/structured_body.py), [window 합치기](../../research/motion_lab/tracked_motion_evaluation.py), [frozen pipeline](../../research/motion_lab/floor_motion_pipeline.py)
- [ExecuTorch export](https://docs.pytorch.org/executorch/stable/using-executorch-export.html), [Android/XNNPACK](https://docs.pytorch.org/executorch/stable/using-executorch-android.html)
- [LiteRT Torch 변환](https://github.com/google-ai-edge/litert-torch/blob/main/docs/pytorch_converter/README.md)
