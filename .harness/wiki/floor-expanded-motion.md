# 바닥 입력 수정·6인 재학습·새 S8 검증 결과

**실행은 완료했지만 고품질3D 목표는 실패했다.** 실제 바닥 자세 입력은 개선됐고6명으로 재학습했으나, 새 S8 primary의 같은 GT point에서 관절 오차가241.0→276.0mm로 악화했다. 새 모델은 진단용 bundle로만 보존하며 앱·서버·기존 default로 승격하지 않았다.

Mac CPU12,000step·663.422초, VAL S7에서 step9,000(220.777mm)을 선택했다. 사전 품질 기준을 통과한 VAL checkpoint는 없었다. 선택 후 미사용 S8 primary600개와 사전 등록 floor 보조150개를 한 번의 paired campaign으로 검증했다. 보조 자료는 primary에 합치지 않았다. 이후 재학습·튜닝하지 않았다.

## Fact / 같은 미사용 영상의 이전·새 전체 pipeline

| 구분 | 이전 반환 | 새 반환 | 공통 반환의 이전→새 관절 오차 | 전체native PCK150 이전→새 | 판정 |
| --- | ---: | ---: | ---: | ---: | --- |
| primary4구간600frame | 566/600(94.33%) | 575/600(95.83%) | 241.0→276.0mm, 공통566frame | 36.83→32.88% | 실패·정확도 악화 |
| 별도 floor150frame | 142/150(94.67%) | 150/150(100%) | 539.7→512.5mm, 공통142frame | 0.76→10.24% | 여전히 심각한 실패 |

관절 오차는 **두 pipeline이 모두 반환한 같은 원래frame·같은 GT-valid14core point**의 가중 평균이다. PCK150은 전체 GT point 중 오차≤150mm인 비율이며 missing은 실패로 센다. primary의 공통566/new-only9/neither25를 모두 기록했다. 보조는 공통142/new-only8/neither0이다. 서로 다른 유효 subset의 조건부 오차만 비교하지 않았다. primary 조건부 clip 평균은 이전240.75/새278.35mm이며 위의 공통point 가중 평균과 집계 방식이 다르다.

| primary 구간 | 이전→새 반환/150 | 같은 point 이전→새 오차 | 새 velocity 오차 / 정적 기준 | 실제 관찰 |
| --- | ---: | ---: | ---: | --- |
| q1 걷기·팔·회전 | 116→125 | 237.0→268.0mm | 1.095 / .664m/s | 반환83.33%, 팔/다리와 시간 변화 실패 |
| q2 숙임·팔 | 150→150 | 355.6→304.3mm | 1.134 / .639m/s | 일부 개선, planar·시간 기준 실패 |
| q3 의자 recline | 150→150 | 196.1→303.7mm | .313 / .154m/s | 몸통·팔 방향을 잘못 복원 |
| q4 숙임·무릎 | 150→150 | 174.2→226.4mm | .401 / .280m/s | kneel을 서 있는 자세처럼 복원 |

primary4구간 모두 velocity≤정적기준.9 조건을 실패했다. 공통 point의 Z MAE도123.8→128.6mm로 악화했다. 개별 primary zeroZ 대비 깊이 gate는 통과했지만 전체3D 품질 성공을 뜻하지 않는다. 사전 hardreacquire edge 규칙을 적용했으며 이번 primary/보조에서 제외된 hardreset edge는 old/new 모두0이었다.

새 floor의 자체 조건부 오차는516.7mm, Z MAE408.1mm(0-depth 기준402.0mm), velocity1.966m/s(정적.340m/s), RMS속도는 참조6.49배였다. 이는 동작 충실도가 아닌 과도한 변동이다. 실제 source2085의 사람은 prone pushup인데 새3D는 거의 서 있는 자세였다. 입력 crop이 실제 사람을 따라가는 것과3D 재현 정확도는 별도로 평가했다.

[미사용 floor 비교 영상](../../research/runs/floor-expanded-motion-mac-v1/final-S8-paired-test/supplemental-floor/source-render-separate-supplement-v1/S8-separate-floor-source-GT-old-new.mp4), [floor 처음·중간·끝](../../research/runs/floor-expanded-motion-mac-v1/final-S8-paired-test/supplemental-floor/source-render-separate-supplement-v1/S8-floor-first-middle-last.jpg), [의자 동작 비교](../../research/runs/floor-expanded-motion-mac-v1/final-S8-paired-test/source-render-paired-v2/S8-Seq1-cam0-q3.mp4), [무릎 동작 비교](../../research/runs/floor-expanded-motion-mac-v1/final-S8-paired-test/source-render-paired-v2/S8-Seq1-cam0-q4.mp4).

## Fact / 바뀐 입력과 학습 자료

whole-native YOLOX-S person target→current RGB FB-LK/RANSAC 추적→그 target에 맞는 fresh MediaPipe pose로 바꿨다. global semantic 지지는 flow/pose로 TTL을 연장하지 않는다. 최대2초의 RGB tracking, loss/white/gap reset, 새 대상 hardreacquire, 현재 관측 없는 pose는 null을 적용했다. threshold 하향·stale landmark 복사·GT crop/filter·MP image.z/world3D는 사용하지 않았다. YOLOX와 MediaPipe는 pretrained2D frontend이고3D 모델은 직접 학습한299,361 parameter RGB+image2D temporal/FK다.

같은 controlled seen floor에서 S3 53→116/130, S5 10→137/150으로 반환이 늘었다. 신규 관측 source2D limb 오차20.82/16.24px·PCK@native대각선.025는98.01/99.30%, 공통점 중앙값은 악화하지 않았다. negative74/35/32frame의 false pose는 모두0이었다. S3 rolling hip 오차와13개 S5 missing은 남았다. 실제8초 TRAIN floor cache는 S3 386/400, S5 399/400이었다. 이 전체 구간은 controlled probe와 시작·preroll이 달라 matched old/new 비교로 세지 않는다.

TRAIN S1..S6의48구간×8초=12,800native, VAL S7의4구간×6초=600, FINAL S8의4구간×6초=600을 동결했다. TRAIN 중심은{1,2,5,6,9,10,13,14}/16으로 기존 floor 시간대와 추가 시간대를 포함했다. VAL/TEST는4quarter다. 공식 동작 class는 없고 raw 영상의 동작 설명을 썼다. 이전 VAL S4/TEST S5는 이미 본 자료여서 이번 TRAIN으로 사용했다. 새로운 미사용 사람은 S8이다.

새 floor 보조는 자체모델/전처리 결과를 보기 전에 RAW만 검사해 source2010..2159, preroll1960..2009를 동결했다. 내려가기→약4.5초 prone pushup→일어나기 시작이며6초 전체가prone는 아니다. primary와 겹치지 않고 선택 동결까지 feature를 봉인했다. 원래56개 source registry와52개 실제 TRAIN/VAL cache, S8의 source-only4개, 별도 보조 provenance를 학습 join에 고정했다. body/mean/planar는 TRAIN-only, 정합 offset·PA·test신체 길이 fit은 없다. split/clock/sourceSHA/통계 독립 검수를 통과했다.

TRAIN present12,615/12,800·contextemit12,612, VAL600/600이었다. loss1/.5/.03·Adam·시간 공유 dropout/noise·균형 sampler·299k 구조는 유지했고, fresh seed17로12,000step/900초 한도 안에서 실제663.422초 학습했다. 이전 전체 pipeline과 데이터·전처리·TRAIN body가 함께 달라졌으므로 특정 한 요소가3D 악화를 일으켰다고 단정하지 않는다.

MPI-INF-3DHP는 multicamera markerless 재구성 benchmark이며 optical marker GT나 임의 실영상의 절대 정확도 증명은 아니다. **자료와 이번 학습 가중치는 비상업 연구 전용이며 상용 이용할 수 없다.** 같은 연구실의 새 사람 검증이지 모든 촬영 환경의 일반화 증명이 아니다.

## Procedure / 동결된 진단용 public API

새 cache/output 디렉터리는 존재하지 않아야 한다. 기존 `.venv-motion`에서 아래를 실행한다. 이미 소비한 primary/보조 campaign driver를 재실행해 선택하지 않는다. 저장 결과 읽기와 frozen cache replay를 사용한다.

```sh
cd '/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab'
PYTHONPATH=. .venv-motion/bin/python - <<'PYCODE'
import torch
from research.motion_lab.floor_motion_pipeline import load_floor_motion_pipeline

torch.set_num_threads(2)
pipeline = load_floor_motion_pipeline(
    "/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/floor-expanded-motion-mac-v1/frozen-pipeline",
    device="cpu",
)
result = pipeline.predict_video(
    "/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/video-squat/player/video.mp4",
    "/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/my-floor-squat-cache",
    output_dir="/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/my-floor-squat-output",
)
print(result["prediction_3d"].shape)
print(int(result["prediction_valid_mask"].sum()))
PYCODE
```

출력은 root-relative17joint·metres이고 현재 missing/문맥 부족은 false mask와NaN이다. 한 인물을 추적하며 동시 다인 identity reID는 지원하지 않는다. upright·square pixel·native각변16..4096을 지원하고 회전 metadata/non-unitSAR는 거부한다. 자동 구간은1..2048frame이며 긴 영상은 연속 `source_frame_indices`를 명시한다. benchmark AVI는 `source_fps=25`처럼 공식 ordinal clock을 명시했다. 손 방향·bone 축 twist·skin character·전역 이동 경로는 검증 범위 밖이다.

새 실제1024×576/640×360 publicAPI는 각각300/300 반환했고33.774/31.801초 걸렸다. 동일 native ID/rationalPTS에서 해상도 변경의 예측 차이는 평균3.492mm·p9510.087mm였지만 이는 **GT 오차가 아니다**. 실제 side/deep squat의 깊이와 뻗은 다리를 여전히 잘못 복원했다. CMU322×240는74/154 반환, 알려진 빈 tail80..153의74개는 모두NULL이었다. [일반 영상 결과](../../research/runs/floor-expanded-general-resolution-public-api-v1/report.json), [실제 스쿼트](../../research/runs/floor-expanded-general-resolution-public-api-v1/squat-native1024x576/RGB-crop-own3D-front-side.mp4).

## Check / 독립 QA와 재현 기록

독립 raw MAT mapping/float64 점수 계산으로 primary600와 별도150의 source axis·coverage·정적/planar·깊이·같은 point·velocity·limb·PCK를 확인했다. 두 frozen publicCPU cache API 재현 차이는 모두0m였고 mask/ID/time/NULL이 일치했다. primary 점수 차이 최대4.46e-9, 보조6.17e-9였다. float32 commonXYZ reduction의 최대2.40e-7m 차이는 별도1micrometre 허용 오차로 기록했으며 품질 기준을 바꾸지 않았다. 최초 지나치게 엄격한 QA precision 로그도 보존했다.

fresh Python 전체323개를 통과했다. 최초 실행은 외부ffprobe SIGABRT로1오류가 났고, 해당 모듈2개 isolated 검사와 source 변경 없는 전체 재실행323개가 통과했다. Go build/vet/test/fixture도 통과했다. source/test/runner/Go136개 SHA는 gate부터 최종 QA까지 같았고 두 model/bundle은 그대로다. 새 가중치를 default로 승격하지 않았다. 설치·유료GPU·상용배포·커밋·푸시는 실행하지 않았다.

[학습 보고서](../../research/runs/floor-expanded-motion-mac-v1/report.json), [primary paired 점수](../../research/runs/floor-expanded-motion-mac-v1/final-S8-paired-test/paired-report.json), [별도 floor 점수](../../research/runs/floor-expanded-motion-mac-v1/final-S8-paired-test/supplemental-floor/report.json), [독립 primary QA](../../research/runs/floor-expanded-independent-final-qa-v1/report.json), [독립 floor QA](../../research/runs/floor-expanded-independent-final-qa-v1/supplemental-report.json), [fresh gate 기록](../../research/runs/floor-expanded-verification-v1/final-gate-receipt.json), [계획](../plans/2026-11-17-floor-expanded-motion.md).

## Review / 남긴 판단

- 가장 어려운 결정은 aggregate2D/negative가 좋아도 chair를 사람으로 잡은 후보를 거절하고, 실제 target과 현재 RGB 관측을 분리해 검증한 것이다.
- confidence 하향·stale pose·crop만의person proof·falsepositive를 늘린INT8·S8 튜닝을 기각했다. 실제 오탐과 누락을 숨기거나 미사용 검증을 오염시키기 때문이다.
- 가장 불확실한 것은 자체3D 일반화가 악화한 원인이다. 데이터/전처리/body가 함께 바뀌었고 원인 ablation은 하지 않았다. 확인된 사실은 입력 coverage 개선과3D 오차/방향/시간 재현 실패다. 데이터 양만 늘리면 해결된다고 단정하지 않는다.
