# v0.6.29 릴리즈 노트

### 버그 수정

#### [Android] 버그 제보 제출 실패 수정
- **원인**: 본문 필드에 최근 로그 80줄이 포함되어 서버 2,000자 제한 초과 (HTTP 400)
- **수정**: 본문에서 로그 제거 — 로그는 별도 첨부 파일로만 전송

#### [Android] 강제 종료 후 재시작 시 이전 로그 복원
- **원인**: 앱 강제 종료 시 메모리 로그가 초기화되어 크래시 직전 로그를 확인 불가
- **수정**: 앱 시작 시 로그 파일에서 이전 기록을 복원하여 크래시 원인 추적 가능

---

# v0.6.28 릴리즈 노트

### 버그 수정

#### [iOS] 주행·충전 세션 중복 기록 근본 수정
- **원인**: SessionDetector 인스턴스가 FG 폴링·BGAppRefreshTask·silent push 별로 따로 생성되어 각자 세션 상태를 들고 있어 중복 세션 생성
- **수정**: 세션 시작 판단을 인스턴스 메모리가 아닌 저장소(endTime == nil) 기준으로 변경, 프로세스 공용 락으로 직렬화

#### [iOS] 버그 제보 제출 무반응·로그 크기 초과(413) 수정
- 로그 파일 512KB 초과 시 자동 로테이션, 첨부 로그 최신 1.5MB로 제한
- 필수값 누락·제출 실패 시 말없이 비활성화하지 않고 alert로 안내

#### [Android] 인앱 업데이트 다운로드 실패 수정
- **원인**: APK 다운로드 시 Authorization 헤더가 GitHub CDN 리다이렉트에서 거부되어 다운로드 불가
- **수정**: `downloadApk()`에서 Authorization 헤더 제거 (public repo이므로 불필요)

---

# v0.6.27 릴리즈 노트

### 버그 수정

#### [iOS] 백그라운드·포그라운드 동시 실행 시 세션 중복 기록 수정
- **원인**: 포그라운드 폴링과 BGAppRefreshTask가 1초 차이로 동시 실행될 때 `SessionDetector`가 두 번 호출되어 세션이 중복 기록
- **수정**: `handleRefresh()` 초반에 포그라운드 폴링이 최근 10분 이내면 BG 폴링 전체 skip

#### [Android] 인앱 업데이트 다이얼로그 릴리즈 노트 마크다운 표시 수정
- **원인**: GitHub 릴리즈 노트 본문의 `####`, `**원인**:` 등 마크다운 문법이 그대로 노출
- **수정**: notes 파싱 시 헤더(`#`) · 굵은 글씨(`**`) · 코드(\`) 마크다운 제거 후 표시

#### [Android] 인앱 업데이트 중 앱 강제 종료 방지
- **원인**: FileProvider 등록 전 버전에서 인앱 업데이트 시도 시 `IllegalArgumentException`으로 크래시
- **수정**: `installApk`에 try-catch 추가, 실패 시 직접 설치 안내 메시지 표시

---

# v0.6.26 릴리즈 노트

### 버그 수정

#### [Android] 앱 재시작 후 서비스 오류 1001 반복 발생 수정
- **원인**: `PollingService`가 `BydApiClient`를 별도 생성 시 `restoreSession()` 호출에 `isGuestAccount`를 전달하지 않아 항상 `false` → `userType` 없이 차량 API 호출 → `code=1001`
- **수정**: DataStore에서 `is_guest_account` 값을 읽어 `restoreSession()`에 전달. iOS `BackgroundTaskManager`의 v0.6.24 수정과 동일한 패턴

---

# v0.6.25 릴리즈 노트

### 버그 수정

#### [iOS] 백그라운드 폴링이 등록되지 않는 버그 수정
- **원인**: `BGAppRefreshTask` 스케줄 등록이 `handleRefresh()` 내부에서만 호출되어, 앱 최초 설치 또는 iOS가 task를 취소한 이후 재등록이 이루어지지 않아 BGAppRefreshTask가 영구적으로 실행되지 않는 문제
- **수정**: `startPolling()` 호출 시 `scheduleNextRefresh()`를 함께 실행하여 포그라운드 폴링 시작 때마다 BGAppRefreshTask 등록 보장

#### [iOS] 주행·충전 세션의 배터리 소모 · 소비 전력 · 전비 미기록 수정
- **원인**: 주행 중 BGAppRefreshTask가 한 번도 실행되지 않으면 중간 DataPoint가 없어 `lastDrivingPoint`가 세션 시작 DataPoint 하나뿐 → `endSoc = startSoc` → `energy = 0` → 전비 계산 불가
- **수정**: 중간 DataPoint(세션 시작 1분 초과)가 없는 경우 세션 종료 시점의 `status.batteryPercentage`를 `endSoc`로 사용

#### [iOS] 백그라운드·포그라운드 동시 실행 시 세션 중복 기록 방지 강화
- `detector.process()` 직전에 포그라운드 폴링 타임스탬프를 한 번 더 확인하여, `fetchVehicleStatus` 대기 중 포그라운드로 복귀한 경우에도 중복 세션 기록 방지

---

# v0.6.24 릴리즈 노트

### 버그 수정

#### [iOS] 백그라운드 폴링 완전 불가 — 주행·충전 세션 미기록 수정
- **원인**: `BackgroundTaskManager.handleRefresh()`에서 `restoreSession()` 호출 시 `isGuestAccount`를 전달하지 않아 항상 `false` → BGAppRefreshTask에서 `userType` 없이 `vehicleRealTimeRequest` 호출 → `code=1001` → 조용히 실패 → 백그라운드 폴링 전무
- **수정**: `UserDefaults`에서 `byd.isGuestAccount` 값을 읽어 `restoreSession()`에 전달. 이제 BGAppRefreshTask에서도 `userType`이 올바르게 포함됨

---

# v0.6.23 릴리즈 노트

### 버그 수정

#### [iOS] 앱 재시작 후 자동 폴링이 시작되지 않는 버그 수정
- **원인**: v0.6.21에서 `isLoggedIn = true`를 `fetchVehicleList()` 완료 후로 늦췄는데, 뷰의 `.task(id: selectedVin)`이 `selectedVin` 변경 시 즉시 실행되면서 `isLoggedIn`이 아직 `false`라 guard에 걸려 `startPolling()`이 영원히 호출되지 않는 문제
- **수정**: `restoreSession()`을 원래 순서(isLoggedIn=true 먼저)로 복원. `isGuestAccount` 보장은 `startPolling()` 내부 첫 폴링 직전에 `fetchVehicleList()` 호출로 처리

---

# v0.6.22 릴리즈 노트

### 버그 수정

#### [공통] 로그인 시 1001 오류 발생 수정
- **원인**: BYD 서버가 `pyBYD+...` 문자열을 `appName`으로 보내는 클라이언트를 차단하기 시작. 세션 토큰 만료 후 재로그인 시 1001로 차단됨
- **수정**: 로그인 요청의 `appName` 필드를 빈 값으로 변경

---

# v0.6.21 릴리즈 노트

### 버그 수정

#### [iOS] 앱 재시작 후 서비스 오류 1001 반복 발생 수정 (완전 수정)
- **원인**: 세션 복원(`restoreSession`) 후 `isGuestAccount = false` 상태로 폴링이 먼저 시작되어 `userType` 없이 API 호출 → `code=1001`
- **수정**: 세션 복원 시 `fetchVehicleList()`를 먼저 완료하여 `isGuestAccount`를 확정한 후 폴링 시작. UserDefaults fallback도 함께 유지

# v0.6.20 릴리즈 노트

### 버그 수정

#### [iOS] 앱 재시작 후 서비스 오류 1001 반복 발생 수정
- **원인**: 가족/공유 계정 여부(`isGuestAccount`)가 메모리에만 저장되어, 앱 재시작 후 세션 복원 시 초기값 `false`로 리셋됨 → `userType` 파라미터 없이 차량 API 호출 → `code=1001`
- **수정**: `isGuestAccount` 값을 UserDefaults에 저장/복원 (불완전 수정 — v0.6.21에서 완전 수정)

---

# v0.6.19 릴리즈 노트

### 버그 수정

#### [공통] BYD 서버 1001 오류로 모든 기능 불가 현상 수정
- **원인**: 2026-11-12부터 BYD 서버가 차량 데이터 엔드포인트에 `userType` 파라미터를 요구하기 시작. 가족/공유 계정은 이 파라미터를 서명에 포함하여 전송해야 하며, 없으면 `code=1001` 오류 반환
- **수정**: 차량 목록 조회 시 계정 타입(소유자/게스트)을 자동 감지하고, 공유 계정이면 이후 모든 차량 엔드포인트 요청에 `userType: "1"`을 서명 및 outer envelope에 포함

---

# v0.6.18 릴리즈 노트

### 버그 수정

#### [AOS] 주행 세션이 생성되지 않는 버그 수정
- **원인**: `DataCollector.doPoll()`에 재진입 방지 로직이 없어 이중 poll이 동시 실행 → `SessionDetector`의 activeDriving 상태가 race condition으로 불일치 → 주행 세션 생성 직후 duration < 2분으로 판정되어 삭제
- **수정**: `AtomicBoolean isPolling` guard 추가 (iOS의 `guard !isPolling` 패턴과 동일)

---

# v0.6.17 릴리즈 노트

### 버그 수정

#### [공통] 주행 세션이 종료 후 사라지는 버그 수정
- **증상**: 백그라운드 주행 후 앱 복귀 시 주행 세션이 기록되지 않음
- **원인**: 세션 duration을 `lastDrivingPoint.timestamp - startTime`으로 계산했는데, 중간 폴링 없이 주행이 끝나면 `lastDrivingPoint = startTime`이 되어 duration=0 → 2분 미만 필터에 걸려 세션 삭제
- **수정**: duration 계산을 현재 폴링 timestamp 기준으로 변경, endTime 기록만 lastDrivingPoint 사용

#### [iOS] 주행/충전 세션 중복 생성 버그 수정
- **원인**: 수동 새로고침(`pollNow`)과 폴링 루프가 거의 동시에 `doPoll()`을 호출할 때 각각이 세션을 생성
- **수정**: `doPoll()` 진입부에 재진입 방지 guard 추가

#### [iOS] BGAppRefreshTask 중복 API 호출로 인한 timeout 개선
- **원인**: 백그라운드에서 폴링 sleep이 suspend되면 충전 중 2분 간격임에도 실제 경과 시간이 7분+가 되어 BGAppRefreshTask 중복 실행 방지 기준(5분)을 초과 → 포그라운드 폴링과 동시에 API 호출 → timeout
- **수정**: 중복 방지 기준을 5분 → 10분으로 완화

#### [AOS] Google Play Protect 유해 앱 경고 수정
- **원인**: `REQUEST_INSTALL_PACKAGES` 권한이 Manifest에 선언되어 있었으나 코드에서 미사용 — Play Protect가 malware dropper 패턴으로 분류
- **수정**: 해당 권한 제거

---

# v0.6.16 릴리즈 노트

## iOS

### 새 기능

#### 아이폰 듀오 대응
- 내부 디스플레이(펼침) 환경에서 대시보드가 2컬럼 그리드 레이아웃으로 표시됩니다
- iOS 18 이상에서 탭이 화면 크기에 따라 하단 탭바 또는 사이드바로 자동 전환됩니다

## Android

### 버그 수정

#### GPS 주행 거리 항상 0km로 기록되는 버그 수정
- **원인**: `foregroundServiceType`에 `location`이 누락되어 백그라운드에서 FusedLocationProvider 위치 업데이트가 차단됨
- **수정**: `FOREGROUND_SERVICE_LOCATION` 권한 추가 및 `foregroundServiceType="dataSync|location"` 선언
- 위치 정확도 허용 기준을 50m → 100m로 완화하여 GPS 초기 잠금 전 위치가 버려지는 문제 개선

#### Doze 모드 네트워크 오류 후 복구 속도 개선
- 절전 모드에서 소켓이 끊겨 `IOException` 발생 시 기존에는 다음 폴링까지 2분을 기다렸으나, 이제 30초 후 자동 재시도합니다

---

# v0.6.15 릴리즈 노트

## iOS · Android

### 버그 수정

#### 시동만 켜도 주행 세션이 기록되는 버그 수정
- **증상**: 실제로 출발하지 않고 시동만 켰다 끄면 주행 세션이 기록됨
- **원인**: D단(powerGear=3)+speed=0 상태를 주행 중으로 판정
- **수정**: speed>0인 경우에만 주행 판정. 실제 주행 중 신호대기·회생제동은 이전 주행 상태 기반으로 별도 처리

#### 충전 세션 종료 시간이 실제보다 길게 기록되는 버그 수정
- **증상**: 충전이 끝나도 BGAppRefresh 시점까지 세션이 열린 채로 기록됨
- **수정**: 세션 종료 시 마지막 `isCharging=true` DataPoint의 timestamp·SOC를 endTime·endSoc으로 사용 (주행 세션과 동일한 방식)

#### Android 폴링 중복 실행 방지
- 설정 변경 시 DataCollector가 여러 인스턴스 동시 실행되던 문제 수정

#### Android 제보하기 오류 수정
- 네트워크 호출이 메인 스레드에서 실행되어 앱 오류가 발생하던 문제 수정

---

# v0.6.14 릴리즈 노트

## iOS · Android

### 새 기능

#### 데이터 내보내기 / 가져오기
- 설정 → 데이터 섹션에서 충전·주행·배터리 이력을 JSON 파일로 내보내거나 가져올 수 있습니다
- **내보내기**: 모든 기록을 단일 JSON 파일로 저장 (공유·백업 가능)
- **가져오기**: 기존 기기에서 내보낸 파일을 불러와 데이터 복원 (중복 자동 제외)
- iOS ↔ Android 간 호환 포맷 — 기기 교체 또는 앱 재설치 시 데이터 이전 가능

### 버그 수정

#### 주행 세션 종료 시간이 실제보다 훨씬 길게 기록되는 버그 수정
- **증상**: 짧은 주행(7~30분)이 수백 분짜리 세션으로 기록됨
- **원인**: 앱 suspended 상태에서 주행이 끝나면 BGAppRefresh 실행 시점까지 세션이 열린 채로 유지됨. BGAppRefresh가 세션을 복원(`recover`)한 뒤 현재 시점의 `isDriving=false`로 종료하면서 `endTime = BGAppRefresh 실행 시간`으로 기록됨
- **수정**: 세션 종료 시 BGAppRefresh 실행 시점이 아닌, 마지막 `isDriving=true` DataPoint의 timestamp와 SOC를 endTime·endSoc으로 사용

---

# v0.6.13 릴리즈 노트

## iOS · Android

### 버그 수정

#### 충전 중 주행으로 오판되는 버그 수정
- D단 정차 상태에서 충전을 시작할 때 이전 폴링의 주행 상태와 `gl>0` 조건이 겹쳐 회생제동으로 잘못 판정되던 문제 수정
- 결과: 충전 세션이 기록되지 않고 충전 구간이 주행 세션에 포함되던 현상 해소

#### 1시간 이상 주행/충전 세션이 중간에 끊기는 버그 수정
- 앱이 백그라운드에서 재시작될 때 진행 중인 세션을 1시간 기준으로 강제 종료하여, 편도 1시간 이상 주행이 세션에 기록되지 않던 문제 수정
- 기준 시간 상향: 주행 12시간, 충전 24시간

## iOS

### 개선

#### SessionDetector 세션 로깅 추가
- 주행·충전 세션 시작/종료/삭제, 앱 재시작 시 세션 복원 이벤트가 디버그 로그에 기록됨
- 세션 누락 문제 발생 시 원인 추적 가능

---

# v0.6.12 릴리즈 노트

## iOS · Android

### 새 기능

#### 버그 제보 기능
- 디버그 로그 뷰에서 바로 버그를 제보할 수 있는 기능 추가
- 제보 시 로그 파일이 자동 첨부됨
- Android: 로그 파일 저장 기능 추가

### 버그 수정

#### 버그 제보 전송 오류 수정
- 잘못된 서버 URL로 인해 제보가 전송되지 않던 문제 수정 (iOS · Android)

#### Android 푸시 토큰 등록 문제 수정
- CI 빌드 APK에 푸시 API 키가 누락되어 앱 설치 후 토큰이 서버에 등록되지 않던 문제 수정
- 앱 재시작 시에도 FCM 토큰이 정상 갱신·등록되도록 수정

---

# v0.6.11 릴리즈 노트

## iOS

### 새 기능

#### 데모 모드
- 로그인 없이 앱 UI와 주요 기능을 미리 체험할 수 있는 데모 모드 추가
- 대시보드 → 배터리 상태, 오늘 요약, 이달 통계, 최근 충전 세션을 샘플 데이터로 표시
- 설정 탭에서 "데모 종료" 버튼으로 복귀

---

# v0.6.10 릴리즈 노트

## iOS · Android

### 버그 수정

#### 폴링 중복 실행으로 세션이 쪼개지거나 삭제되는 문제 수정
- 앱 재시작 시 폴링이 중복 실행되면서 복수의 `SessionDetector`가 동시에 세션을 처리하던 버그 수정

**iOS**
- **원인 1**: `DashboardView`의 `.task(id:)` modifier가 포그라운드 복귀 시마다 재실행 → `startPolling` 중복 호출 → 새 `SessionDetector` 생성 → 기존 세션 컨텍스트 단절 → 주행 세션이 ~7분 단위로 분리
- **원인 2**: 포그라운드 폴링 Task + BGAppRefresh가 거의 동시에 깨어나면 두 `SessionDetector` 인스턴스가 같은 DB에 동시 기록 → 중복 DataPoint·DrivingSession 삽입
- **수정 1**: `startPolling`에서 `pollingTask`가 이미 존재하면 skip, `SessionDetector` 재사용
- **수정 2**: 포그라운드 폴링 성공 시 `lastForegroundPollDate` 기록 → BGAppRefresh에서 5분 이내면 세션 처리 skip

**Android**
- **원인**: `PollingService.onStartCommand(ACTION_START)`가 앱 초기화 중 수차례 호출 → `startCollecting()`이 비동기(DataStore 로드)라 guard 없이 여러 `DataCollector` 동시 생성 → 직전 주행 세션이 2분 미만이면 삭제
- **수정**: `ACTION_START`에서 `collectingJob.isActive`이면 skip. 설정 변경용 `ACTION_RESTART` 분리 (guard 없이 무조건 재시작)

---

# v0.6.9 릴리즈 노트

## iOS

### 버그 수정

#### 폴링 중복 실행으로 주행 세션이 쪼개지는 문제 수정 (iOS 선행 배포)
- `DashboardView`의 `.task(id:)` modifier가 포그라운드 복귀 시마다 재실행 → `startPolling` 중복 호출 → 새 `SessionDetector` 생성 → 기존 세션 컨텍스트 단절 → 주행 세션이 ~7분 단위로 분리
- **수정**: `startPolling`에서 `pollingTask`가 이미 존재하면 skip, `SessionDetector` 재사용

---

# v0.6.8 릴리즈 노트

## iOS · Android

### 버그 수정

#### 회생제동 중 충전 세션으로 오기록되는 문제 수정
- 주행 중 감속하면서 speed=0이 되는 순간 `gl`이 양수(회생제동)이면 충전기 연결로 오판 → 충전 세션이 잠깐 기록되던 버그 수정
- **원인**: `instantPowerW > 0 → isDriving=false` 로직이 충전기 연결과 회생제동을 구분하지 못함
- **수정**: 이전 폴링에서 주행 중이었고 `speed=0` + `gl>0`이면 회생제동으로 판단 → `isDriving=true` 유지

---

# v0.6.7 릴리즈 노트

## iOS · Android

### 버그 수정

#### 충전 중 주행 세션으로 오기록되는 문제 수정
- 완속·급속충전기에 꽂혀 있어도 BYD API가 `powerGear=3`을 유지해 `isDriving=true`로 잘못 판정되던 문제 수정
- **원인**: `isDriving = powerGear == 3 || speed > 0` 로직에서 충전기 연결 상태를 구분하지 못함
- **영향**: 충전 중 `isDriving=true` → `isCharging=false` → 충전 세션 생성 불가, 충전 기록 누락
- **수정**: `speed > 0` → 주행, `instantPowerW > 0` → 충전(isDriving=false), 나머지 → powerGear로 판단

---

# v0.6.6 릴리즈 노트 (Android)

## 버그 수정

### 완속 충전 세션 미기록
- 완속 충전 중 BYD API가 `isCharging=false`를 반환하면서 SOC 변화도 없을 때 충전 세션이 기록되지 않던 버그 수정
- **원인**: `apiCharging=false`를 "충전 아님 확정"으로 취급 → 폴링 간격(5분) 내 SOC 미변화 → 세션 시작 불가
- **수정**: `apiCharging` 값에 무관하게 SOC 상승이면 충전 시작, 이전 충전 중이고 SOC 비하락이면 세션 유지

### 설정 화면 버전 정보 미갱신
- 설정 화면 하단 버전 표시가 하드코딩된 값으로 고정되어 업데이트 후에도 이전 버전이 표시되던 문제 수정
- 설치된 APK의 실제 버전(`BuildConfig.VERSION_NAME`)으로 동적 표시

---

# v0.6.5 릴리즈 노트 (Android)

## 새 기능

### 인앱 APK 업데이트
- 설정 → 앱 업데이트 → **업데이트 확인** 버튼으로 새 버전 수동 확인
- 앱 실행 시 새 버전이 있으면 자동으로 업데이트 다이얼로그 표시 (6시간 쿨다운)
- 다이얼로그에서 릴리즈 노트 확인 후 **다운로드 · 설치** 버튼 한 번으로 업데이트
- 다운로드 진행률 실시간 표시
- "나중에" 선택 시 해당 버전 스킵, 다음 버전부터 다시 알림

---

# v0.6.4 릴리즈 노트 (Android)

## 버그 수정

### 야간 완속 충전 세션 미기록
- 완속 충전기에서 순시 전력(`gl`) 값이 0으로 수신되는 경우 충전 세션이 생성되지 않던 버그 수정
- 주차 중 폴링마다 `chargingState` API를 추가 조회하여 `gl=0` 상황에서도 충전 여부를 정확히 판단

## 개선

### APK 업데이트 시 서명 불일치 해소
- CI 빌드를 debug → release로 전환, 고정 keystore 서명 적용
- 동일 패키지명(`com.ggpark.bydstats`)으로 재설치 없이 업데이트 가능
- ⚠️ 기존 debug 빌드(`com.ggpark.bydstats.debug`) 설치 사용자는 **1회 재설치** 필요

### 세션 데이터 자동 백업
- Google 클라우드 백업으로 충전·주행·배터리 이력 유지
- 동일 Google 계정으로 재설치 시 세션 데이터 자동 복원
- 로그인 정보(아이디·비밀번호·토큰)는 보안상 백업 제외 → 재설치 후 재로그인 필요

---

# v0.6.2 릴리즈 노트 (Android)

## 버그 수정

### 주행/충전 세션 목록 미표시 (Android)
- 세션 탭을 데이터가 없는 상태에서 한 번이라도 열면 이후 세션이 정상 저장되어도 화면에 나타나지 않던 버그 수정
- 주행 세션, 충전 세션 모두 해당

### 배터리 이력 필터 기준 시간 고정 (Android)
- 24시간/7일/30일 필터의 기준 시점이 화면을 처음 연 시각으로 고정되어 장시간 사용 시 최신 데이터가 누락되던 문제 수정

---

# v0.6.1 릴리즈 노트

## iOS

### 버그 수정
- **충전 세션 분리 현상** — 야간 완속 충전 중 세션이 여러 개로 쪼개지던 버그 수정
  - 원인: 순시 전력(`gl`) 값이 일시적으로 0을 반환할 때 충전 종료로 오판
  - 수정: `chargingState` API 결과와 SOC 상승 패턴을 추가 보조 신호로 활용
  - 포그라운드 폴링(앱 실행 중)과 백그라운드 갱신(BGAppRefresh) 모두 적용
- **라이브 액티비티 안정성 개선**
  - 앱 재시작 후 진행 중이던 라이브 액티비티가 복원되지 않던 문제 수정
  - 주행·충전 세션 전환 시 간헐적으로 라이브 액티비티가 시작되지 않던 문제 수정
  - 배터리 0%(API 미준비) 상태에서 라이브 액티비티가 잘못 종료되던 문제 수정
  - 백그라운드 갱신 시 주행·충전 종료 후 라이브 액티비티 자동 종료

### 내부 변경
- MQTT 세션 등록 코드 완전 제거

## Android

### 버그 수정
- **폴링 서비스 백그라운드 지속 실패** — 시스템 재시작 후 폴링이 재개되지 않던 핵심 버그 수정
- **Android 11 이하 앱 즉시 종료** — Dynamic Color 미지원 기기에서 발생하던 크래시 수정
- **로그아웃 버튼 미동작** — 설정 화면에서 로그아웃 버튼 클릭이 동작하지 않던 버그 수정

### 앱 로그 화면 연동
- 설정 → 앱 로그에서 폴링 결과, 세션 시작·종료, 오류를 실시간 확인 가능

### 안정성
- 배터리 최적화 예외 요청 추가 (삼성 One UI 등 공격적 절전 정책 대응)
- 서비스 재시작 시 좀비 코루틴 누적 방지
- GPS 거리 계산 스레드 안전성 개선
- MQTT 관련 코드 완전 제거

---

# v0.4.0 릴리즈 노트

## 새 기능

### 시간대별 전기요금 (iOS · Android)
- 충전기 유형 선택으로 요금제 변경 가능
  - **한전 비공용 저압** (가정용 완속, 기본값): 계절·시간대별 차등 요금
  - **한전 비공용 고압** (상업용 고압): 계절·시간대별 차등 요금
  - **직접 입력**: 비공용 이외 충전기 사용 시 단가 직접 입력
- 설정 화면에서 현재 계절 기준 시간대 요금 테이블 실시간 표시
- 충전 비용 계산이 **충전 시작 시간 기준 시간대 요금**으로 정확해짐
  - 예) 야간(22시~08시) 충전 시 경부하 요금 자동 적용
- 요금 데이터: 한국전력 전기자동차 충전전력요금(자가소비용) 2026.4.16 시행 기준

### 앱 로그 화면 (Android)
- 설정 → 진단 → 앱 로그에서 폴링·세션·GPS 이벤트 실시간 확인
- 공유 버튼으로 로그 파일 외부 전송 가능

### GPS 주행거리 트래킹 (Android)
- 주행 세션 시작 시 자동 GPS 트래킹 시작
- ODO 데이터 없을 때 GPS 거리를 주행 세션에 기록

### 홈 위젯 (Android)
- 앱 없이 배터리·충전 상태·주행 가능 거리 홈 화면 확인

---

## 버그 수정

### 주행 세션 중복 생성 버그 (iOS · Android)
- **원인**: 네트워크 오류(cancelled / timeout) 발생 시 즉시 throw → isDriving=false 오판 → 세션 종료 후 재시작
- **수정**: 마지막 5번째 시도까지 재시도 후 throw, 오류 세션은 노이즈 필터(2분 미만) 로 자동 삭제

### 데이터 기록 불량 버그 (iOS · Android)
- **원인**: `vehicleRealTimeResult`에서 `soc=nil` 응답을 배터리 0%로 기록
- **수정**: soc 필드 없으면 재시도, 0% 데이터 포인트 필터링

### JSON String 타입 숫자 파싱 실패 (Android)
- BYD API가 숫자를 `"75"` 형태의 String으로 반환하는 경우 파싱 실패 → 0 처리되던 문제 수정

### 충전·주행 세션 에너지/비용 계산 오류 (Android)
- 세션 종료 시 `endSoc` 미업데이트 → `energyKwh=0`, `estimatedCostKrw=0` 버그 수정

---

## 기술 변경

- 화이트박스 테스트 추가 (Android): VehicleStatusTest, VehicleStatusParserTest, SessionDetectorTest, WidgetDataStoreTest
- 파싱 로직(`parseVehicleStatus`, `jsonInt`, `jsonDouble`) 파일 레벨 분리로 테스트 가능성 개선

---

## 플랫폼별 지원 현황

| 기능 | iOS | Android |
|---|:---:|:---:|
| 실시간 차량 상태 | ✓ | ✓ |
| 충전·주행 세션 기록 | ✓ | ✓ |
| 시간대별 전기요금 | ✓ | ✓ |
| GPS 주행거리 | ✓ | ✓ |
| 홈 위젯 | ✓ | ✓ |
| 라이브 액티비티 | ✓ | — |
| 앱 로그 화면 | — | ✓ |
