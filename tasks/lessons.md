# 교훈

## iOS 실기기 설치는 반드시 `xcrun devicectl`을 사용할 것
- `xcodebuild build install`의 `install` 액션은 로컬 파일시스템 경로에 설치하는 것이지 실기기에 올리지 않는다.
- 실기기 설치는 `xcrun devicectl device install app --device <UDID> <앱.app 경로>` 로 해야 한다.
- 빌드 결과물 경로: `~/Library/Developer/Xcode/DerivedData/<앱>-*/Build/Products/Debug-iphoneos/<앱>.app`

## 충전 세션은 전력(gl)만으로 판정하지 말 것
- 야간 완속은 차량이 잠기면 `gl=0`이어도 SOC가 오른다. `isCharging = gl > 0`이면 폴링이 살아 있어도 세션이 안 열린다.
- 충전 여부 공식 신호(`chargingState`)가 있으면 폴링에 넣고, 없거나 실패할 때만 SOC 변화를 보조로 쓴다.
- `poll ok` 로그에 판정 입력(gl, isCharging, apiCharging)을 남겨야 다음 제보를 로그로 가를 수 있다.

## apiIsCharging=false는 "충전 아님 확정"이 아니다
- BYD API는 완속 충전 중에도 `isCharging=false`를 반환하는 경우가 있다.
- 기존 로직은 `apiIsCharging==false`이면 `socUp`만 반환했는데, 5분 폴링 간격 내 SOC 변화가 없으면 `socUp=false` → 세션 시작 불가 / 직후 종료.
- 수정: `apiIsCharging` 값에 무관하게 SOC 상승 → 충전 시작, 이전 충전 중 + SOC 비하락 → 충전 유지로 통일.
- API false는 "불확실"로 취급하고 SOC 패턴으로만 판단. API true/gl>0만 확실한 양성 신호.

## recoverOrphanSessions의 force-end 기준은 실제 최대 세션 시간보다 길어야 한다
- 기존 1시간 기준으로 force-end 하면, BGAppRefreshTask가 15분마다 새 SessionDetector를 생성할 때 1시간 이상 진행 중인 주행/충전 세션을 강제 종료시킨다.
- 편도 1시간 이상 주행 시: 포그라운드에서 세션 시작 → 앱 kill → BGAppRefreshTask 두 번째 실행(~75분 후) → force-end → 이후 포그라운드 복귀 시 미완료 세션 없음 → 세션 미생성.
- 수정: 주행 12시간, 충전 24시간으로 기준 상향. iOS·Android 동일하게 적용.

## withDrivingResolved 회생제동 판정은 직전 speed>0 조건이 필수
- `withDrivingResolved`에서 `previous.isDriving=true + speed=0 + gl>0`만 보면, 정차 중 충전기 연결 초기에도 회생제동으로 오판한다.
- 실제 시나리오: `powerGear=3 + speed=0 + gl<0` → isDriving=true(D단 대기) → 다음 폴링에서 충전 시작(`gl>0`)되면 previous.isDriving=true이므로 회생제동 판정 → isDriving=true 고정 → 충전 세션 미기록 + 주행 세션 오염.
- 수정: `(previous?.speed ?: 0.0) > 0.0` 조건 추가. 직전 폴링에서 실제 이동 중이었어야만 회생제동으로 인정.
- iOS·Android 공통 적용 필요.

## BYD API는 서버 측 변경으로 갑자기 필수 파라미터가 추가될 수 있다
- 2026-11-12: 차량 데이터 엔드포인트에 `userType` 파라미터가 갑자기 필수화 → 공유 계정에서 code=1001.
- 파라미터가 outer envelope에만 있으면 1007 (서명 불일치). signFields와 outerList 양쪽에 추가해야 한다.
- 엔드포인트별 차이 주의: `/control/smartCharge/`, `/app/account/`에는 보내면 안 됨 (8002).
- pyBYD 오픈소스 레포 https://github.com/jkaberg/pyBYD 를 참고하면 서버 변경 대응이 빠름.

## 태그·푸시·릴리즈는 명시적 허락 후에만 실행할 것
- 커밋은 자율적으로 해도 되지만, `git tag` / `git push` / 릴리즈 생성은 외부(CI, 배포)에 영향을 준다.
- 반드시 사용자에게 "태그 & 푸시할까요?" 확인 후 진행. 허락 없이 선행 금지.

## 메모리 상태(isGuestAccount 등)는 앱 재시작 후 초기화된다 — 반드시 영속 저장해야 한다
- Keychain/UserDefaults에 없는 상태는 앱 재시작 → restoreSession 복원 시 기본값으로 돌아간다.
- 증상: 로그인 직후는 OK → 앱 재시작 후 동일 오류 반복 발생 (재현이 어려워 처음엔 놓치기 쉬움).
- 대응: 세션 복원에 필요한 모든 플래그는 UserDefaults 또는 Keychain에 저장/복원.

## iOS/Android 폴링 함수에는 반드시 재진입 방지(isPolling guard)를 넣어야 한다
- 이중 poll race condition: 로그에서 7ms 차이로 doPoll이 동시 실행되는 케이스가 50+ 발생.
- SessionDetector의 activeDriving(var)이 thread-safe하지 않아, 세션 생성 직후 다른 coroutine이 종료 처리 → duration < 2분 → 세션 삭제.
- iOS: `guard !isPolling else { return }` / Android: `AtomicBoolean.compareAndSet(false, true)` + `finally { set(false) }`.
- pollOnce() 같은 외부 트리거가 있으면 반드시 같은 guard를 공유해야 한다.

## instantPowerW>0 → isDriving=false는 회생제동 케이스도 잡는다
- 충전기 연결 판정을 위해 `instantPowerW > 0 → isDriving=false`를 추가하면, 주행 중 감속 시 speed=0이 되는 순간 gl이 양수(회생제동)이어도 isDriving=false → 충전 세션 오기록.
- 충전기 연결과 회생제동 구분: "이전 폴링에서 주행 중 + speed=0 + gl>0"이면 회생제동.
- 수정: `withDrivingResolved(previous)` 함수로 isDriving을 withChargingResolved 이전에 보정.
- withDrivingResolved는 withChargingResolved 반드시 이전에 호출해야 한다. 순서가 바뀌면 효과 없음.

## powerGear=3은 isDriving 판정의 최종 기준이 아니다 — speed>0이 필수
- BYD 차량은 시동만 켜도(speed=0, 정차) powerGear=3을 유지한다.
- `isDriving = powerGear == 3`이면 시동 켜고 출발 안 해도 주행 세션이 시작됨.
- 올바른 기본 판정: `speed > 0` → 주행, `instantPowerW > 0` → 충전, else → **false** (speed=0이면 주행 아님).
- 신호대기·회생제동은 `withDrivingResolved`에서 처리: 이전 isDriving=true && 현재 speed=0 && powerGear=3 → isDriving=true 유지.
- 이 패턴으로 시동만 켠 정차(이전 isDriving=false)와 주행 중 정차(이전 isDriving=true)를 구분.

## 폴링 중복 실행은 세션을 쪼개거나 삭제한다 (iOS · Android 공통)
- iOS: SwiftUI `.task(id:)` modifier가 포그라운드 복귀 시마다 재실행 → `startPolling` 중복 호출 → 새 `SessionDetector` → 세션 분리
- Android: `PollingService.onStartCommand(ACTION_START)`가 앱 초기화 중 여러 번 호출 + `startCollecting()`이 비동기라 guard 없음 → 여러 DataCollector 동시 생성 → 직전 짧은 주행 세션 삭제
- iOS 방어: `startPolling`에서 `pollingTask != nil`이면 skip. `SessionDetector` 재사용.
- Android 방어: `ACTION_START`에서 `collectingJob.isActive`이면 skip. 설정 변경은 `ACTION_RESTART`로 분리.
- 로그 진단: iOS에서 `vehicleRealTimeRequest`가 쌍으로 나오면 복수 Task 실행 중. Android에서 "PollingService 시작"이 연속 여러 번이면 중복.

## Android `startCollecting()`은 `cancelAndJoin()`으로 이전 job 완전 종료 후 시작해야 한다
- `collectingJob?.cancel()` 후 바로 새 코루틴을 launch하면, 이전 job이 `dataStore.first()` 같은 suspend point를 통과하기 전에 취소 예외를 받지 못해 두 DataCollector가 동시에 실행될 수 있다.
- 설정 변경 시 `PollingService.restart()`가 연속 5회 호출되면 DataCollector 5개가 동시에 폴링 → 로그에서 1초 내 "poll ok" 6회 동시 발생.
- 수정: `val prevJob = collectingJob; collectingJob = scope.launch { prevJob?.cancelAndJoin(); ... }` 패턴 사용.
- 이렇게 하면 연속 restart가 와도 각 job이 이전 job 종료를 기다리므로 단일 DataCollector 보장.

## AOS 충전 목록은 진행 중 세션을 숨기지 말 것
- `endTime == null` 필터는 “기록이 없다”와 구분되지 않는다. iOS는 미완료를 보여 준다.

## 새 Swift 파일은 project.pbxproj에 수동 등록이 필요하다
- Xcode 프로젝트에 파일을 직접 생성(Write 도구 등)하면 pbxproj에 자동으로 등록되지 않아 빌드 시 "Cannot find type in scope" 오류 발생.
- 등록 위치 3군데: PBXBuildFile, PBXFileReference, PBXGroup(해당 폴더), PBXSourcesBuildPhase.
- UUID는 24자리 hex: `python3 -c "import uuid; print(uuid.uuid4().hex[:24].upper())"` 로 생성.
- 또는 xcodegen 사용: `project.yml`의 `sources: path: BydStats`가 폴더 전체를 포함하므로 `xcodegen generate`로 재생성하면 자동 등록됨 (단, Info.plist 버전 값이 project.yml 기준으로 초기화될 수 있으므로 주의).

## todo.md는 구현 전에 작성하고, 완료 시 즉시 표시할 것
- CLAUDE.md 규칙: 계획 먼저 → 검토 → 구현 → 완료 표시 순서
- 반복적으로 어기는 패턴: 구현을 먼저 시작하고 todo.md를 나중에(또는 사용자 지적 후) 업데이트
- 올바른 순서: (1) tasks/todo.md에 체크리스트 작성 → (2) 계획 검토 → (3) 구현 → (4) 각 항목 완료 즉시 `[x]` 표시
- Auto mode여도 예외 없음. 코드 수정 전 반드시 todo.md 먼저.

## GitHub 태그 버전 suffix는 파싱 시 모두 제거할 것
- `v0.6.12_hotfix` 같이 `_` suffix가 붙은 태그를 버전 비교에 사용하면, `_` 이후 문자열이 숫자로 변환되지 않아 0으로 인식 → 이전 버전보다 낮게 판정 → 업데이트 안내 미표시.
- `normalizeVersion`에서 `-`, `+` 외에 `_`도 제거해야 함: `substringBefore("_")` 추가.
- 태그 suffix 규칙: 관례상 `-`를 쓰는 것이 안전하나(`v0.6.12-hotfix`), 코드에서 둘 다 처리할 것.

## recover 후 세션 종료 시 endTime은 마지막 DataPoint 시간으로 설정해야 한다
- recover() 후 process(isDriving=false 또는 isCharging=false)가 호출되면 endTime = 현재 시간(BGAppRefresh 실행 시점)으로 기록됨.
- 실제 주행이 17:22에 끝났어도 BGAppRefresh가 01:44에야 실행되면 508분 주행으로 기록됨.
- 주행·충전 세션 모두 동일하게 적용해야 함. 주행만 고치면 충전은 여전히 오기록됨.
- 수정: 세션 종료 시 DB에서 해당 세션 기간 중 마지막 isDriving=true (또는 isCharging=true) DataPoint를 조회 → 그 timestamp·batteryPercent를 endTime·endSoc으로 사용.
- iOS: `lastDrivingPoint(after:)` + `lastChargingPoint(after:)` 두 메서드 모두 필요.
- Android: DAO에 `lastDrivingPointAfter()` + `lastChargingPointAfter()` 두 쿼리 모두 필요.
- endSoc도 같은 DataPoint에서 가져와야 충전 후 SOC가 높아진 경우 energyKwh가 음수가 되는 문제를 방지할 수 있음.

## isPolling/로딩 플래그는 defer로 해제할 것
- early return(guard, if-return 등)이 있는 함수에서 시작 시 플래그를 세우고 끝에 해제하면, early return 시 플래그가 해제되지 않아 무한 스피너가 발생한다.
- iOS: `isPolling = true` 후 `guard batteryPercentage > 0 else { return }` → `isPolling = false` 미실행.
- Android: `soc=0` → return → `_currentStatus = null` 유지 → CircularProgressIndicator 무한.
- 수정: iOS는 `defer { isPolling = false }`, Android는 null 상태일 때 에러 메시지 설정으로 로딩 탈출.
- **원칙**: 폴링/로딩 플래그는 항상 `defer`로 해제. early return 경로를 모두 점검할 것.

## Android Manifest 권한은 실제 사용하는 것만 선언할 것
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`를 Manifest에 선언했지만 코드에서 실제로 호출하는 곳이 없음.
- 사용하지 않는 권한을 선언하면 시스템(특히 삼성 OneUI)이 배터리 관련 앱으로 분류해 경고 다이얼로그를 띄울 수 있음.
- Play 스토어에서도 해당 권한은 특별 허가(Policy 예외) 대상이므로 미사용이면 반드시 제거.

## Android 14에서 dataSync 포그라운드 서비스는 6시간 제한이 있다
- `foregroundServiceType="dataSync"` + `FOREGROUND_SERVICE_DATA_SYNC` 권한 조합은 Android 14(API 34)부터 앱당 누적 6시간 실행 후 시스템이 강제 종료함.
- 장시간 백그라운드 모니터링 앱은 `connectedDevice` 또는 `mediaPlayback` 타입 검토 필요, 또는 6시간 제한을 인지하고 재시작 로직 보완.

## Android 포그라운드 서비스에서 위치 접근 시 foregroundServiceType에 location 필수
- `foregroundServiceType="dataSync"`만 선언하면 Android 10+에서 앱이 백그라운드일 때 FusedLocationProvider가 위치 업데이트를 주지 않는다.
- GPS 트래킹이 시작(`requestLocationUpdates`)은 되지만 콜백이 오지 않아 `accumulatedDistanceKm`이 항상 0으로 남는다.
- 수정: `FOREGROUND_SERVICE_LOCATION` 권한 추가(Android 14+) + `foregroundServiceType="dataSync|location"`.
- LocationTracker 정확도 기준 `accuracy > 50f`는 GPS 초기 잠금 전 업데이트를 모두 버릴 수 있음 → `100f`로 완화.

## Android Doze 모드 IOException은 재시도 interval 단축으로 대응한다
- 화면 꺼짐 후 Doze 모드에서 Keep-alive 소켓이 끊기면 `IOException: unexpected end of stream` 발생.
- 기존 코드는 에러 후에도 정상 interval(충전 중 2분)을 그대로 기다려 한 사이클 데이터 누락.
- 수정: `scheduleNextPoll()`에서 `_error.value != null`이면 30초 후 재시도.
- ServerError 1008(차량 절전)은 이미 5분 간격으로 계속 시도 중이므로 interval 단축 효과 없음 — 차량 자체 문제.

## 새 iOS API는 반드시 최소 배포 타겟을 확인한 뒤 적용할 것
- `Tab()` 구문과 `.tabViewStyle(.sidebarAdaptable)`은 iOS 18+ 전용.
- 프로젝트 최소 타겟(iOS 17)과 맞지 않아 빌드 에러 18개 발생.
- 대응: `if #available(iOS 18, *)` 분기 또는 `@ViewBuilder` extension으로 조건부 적용.
- 규칙: 새 SwiftUI API 적용 전 `project.yml`의 `deploymentTarget` 먼저 확인.

## 아이폰 듀오 내부 디스플레이는 horizontalSizeClass == .regular
- 내부(펼침, 626pt): `.regular` / 외부(접힘, 466pt): `.compact` — 기존 `horizontalSizeClass` API 그대로 사용.
- iOS 27 SDK 빌드 시 추가 API 없이 `horizontalSizeClass`로 분기 가능.
- iOS 27.1 SDK에서 힌지 API, vertical tab bar 등 추가 폴더블 전용 API 제공.
- `List`, `GeometryReader`, `frame(maxWidth: .infinity)` 기반 뷰는 별도 수정 없이 자동 대응됨.

## 세션 duration 계산은 반드시 현재 폴링 timestamp 기준으로 해야 한다
- `lastDrivingPoint(after: startTime)`의 predicate가 `timestamp >= startTime`이므로 세션 시작 DataPoint 자체도 포함됨.
- 중간 폴링 없이 (앱 background→suspended) 주행이 끝나면 lastDrivingPoint = startTime과 동일 timestamp → `duration = 0` → 2분 미만 → 세션 삭제.
- 1시간 주행도 "폴링이 한 번만 성공"했으면 duration=0으로 계산되어 사라진다.
- 수정: `duration = timestamp.timeIntervalSince(session.startTime)` (현재 폴링 시각 기준), `endTime`은 별도로 `actualEndTime` 사용.
- 충전 세션은 `guard duration >= 120` 필터가 없으므로 해당 없음 — 주행 세션만 적용.

## doPoll 재진입 방지는 함수 진입부에서 isPolling guard로 처리할 것
- `pollNow()`와 폴링 루프가 동시에 `doPoll`을 호출하면 두 코루틴이 각각 `activeDriving=nil`을 보고 driving session started를 중복 생성한다.
- 로그 증거: `vehicleRealTimeRequest`가 10ms 간격으로 두 번 나타남 (serial이 서로 다름).
- 수정: `doPoll()` 첫 줄에 `guard !isPolling else { return }` 추가 — `isPolling = true` **이전**에 위치해야 한다.
- `isPolling`이 @Observable 프로퍼티이므로 MainActor에서 안전하게 체크 가능.

## iOS 버그 수정 시 Android(AppViewModel)도 반드시 함께 확인할 것
- shared 모듈(BydApiClient 등)만 보고 "공통 수정됐다"고 넘어가면, AppViewModel에서 해당 메서드를 호출하는 쪽이 누락된다.
- 실제 사례: iOS `isGuestAccount` 영속 저장 버그(v0.6.20~v0.6.24)를 수정할 때 `BydApiClient.restoreSession()`에 파라미터를 추가했지만 `AppViewModel.restoreSession()` 호출부에 `isGuestAccount` 전달 및 DataStore 저장/복원을 추가하지 않아 AOS에서 동일 버그 지속.
- 체크리스트: iOS 수정 완료 후 "Android 호출부도 같은 변경을 했는가?" 반드시 확인.

## 앱 코드와 CI(release.yml)는 항상 함께 업데이트할 것
- 새 환경변수(BuildConfig 필드, Info.plist 키 등)를 앱에 추가할 때 `.github/workflows/release.yml`에도 해당 secret 주입을 반드시 같은 커밋에 추가해야 한다.
- 누락되면 CI 빌드 APK에 빈 값이 들어가 조용히 실패함 — 사용자도, 서버도 오류를 인식하지 못함.
- 실제 사례: `PushRegistrar.kt` 추가 시 `PUSH_API_KEY`를 `release.yml`에 누락 → 모든 CI 빌드 APK의 토큰 등록이 8월부터 전부 실패.
- todo.md 체크리스트에 항상 포함: `[ ] release.yml에 관련 secret 추가`

## 세션 "시작" 판단은 인스턴스 메모리가 아니라 저장소를 기준으로 할 것
- iOS는 SessionDetector 인스턴스가 여러 개 생긴다: 포그라운드 폴링(AppState), BGAppRefreshTask, silent push(AppDelegate → BackgroundTaskManager).
- 각 인스턴스가 `activeDrivingSession`을 따로 들고 있어서, 늦게 만들어진 인스턴스는 이미 저장된 열린 세션을 모른 채 새 세션을 또 만들었다.
- 로그 증거(제보 #25, v0.6.25): `06:53:21.972 driving session started` / `06:53:23.150 driving session started` — 1.2초 간격 두 번. 이후 두 세션이 각각 종료되어 같은 주행이 2건(각 25.0km)으로 기록됨.
- `lastForegroundPollDate` 10분 가드로는 못 막는다. 앱 콜드 스타트처럼 FG/BG가 동시에 시작할 때는 둘 다 가드를 통과한다(BG가 검사한 시점엔 FG가 아직 기록을 안 남김).
- 수정: 시작 판단 시 (1) 저장소에서 `endTime == nil`인 세션을 먼저 찾아 이어받고, (2) "확인 → 생성 → 저장" 구간을 프로세스 공용 락으로 직렬화하고, (3) 새 세션은 즉시 `save()`.

## 서버 응답 코드 오류(1008 등)는 재시도 간격을 줄여도 풀리지 않는다 (#33)
- 로그 증거(제보 #33, 2026-12-14): 차량이 절전/오프라인일 때 `vehicleRealTimeRequest`가 `code=1008 msg=서비스 오류(1008)`로 거부된다. 이 문자열은 앱 소스가 만드는 값이 아니라 BYD 응답의 `code`/`message`를 그대로 올린 것(`BydApiClient.kt` `performRequest`)이다.
- 같은 로그에서 같은 토큰으로 `poll ok: soc=84`가 한 번 성공한다 → 요청 형식·세션 문제가 아니라 그 시점 차량(TBox)이 깨어 있었는지의 문제.
- v0.6.16에서 Doze 대응으로 넣은 `_error != null → 30초` 규칙이 모든 에러에 적용되어, 1008 상태에서 6일간 2,684회(하루 최대 1,143회, 30~31초 간격) tbox 웨이크 요청이 나갔다. 그 사이 로그 256KB가 동일 오류 한 줄로 채워져 제보 로그가 분석 불가가 됐다.
- 수정: `PollRetryPolicy`로 실패를 NETWORK / SERVER / CONTROL_TIMEOUT / DATA_NOT_READY로 나눠, 네트워크·soc=0만 30초 재시도하고 서버 거부(1008)·ControlTimeout은 정상 폴링 간격을 지킨다. 같은 실패 로그는 1회차와 10회마다만 남긴다.
- iOS는 원래 에러 시에도 주차 간격을 유지해 이 문제가 없다 — 두 플랫폼 재시도 정책이 다르다는 점을 항상 함께 볼 것.

## Android silent push는 서비스가 수집 중이 아닐 때도 폴링을 되살릴 수 있어야 한다 (#42·#43~#48)
- 제보 #42·#43~#48(0.6.29) 로그에서 `PollingService 시작`이 반복되고 몇 시간씩 로그가 완전히 끊긴 구간이 나왔다(#42 4회 23.9h, 기기 B 12회 58.6h). 앱이 살아 있을 때는 5분 경계에 FCM push로 폴링되므로 push는 정상 수신이었다.
- 원인: 프로세스가 죽어 `dataCollector == null`인 상태에서 FCM silent push가 `ACTION_POLL_NOW`로 서비스를 깨워도 `dataCollector?.let { pollOnce() }`만 실행해 아무 일도 하지 않았다. 포그라운드 승격도 수집 재개도 없어 사용자가 앱을 열 때까지 '꺼짐' 상태로 남는다.
- iOS는 같은 silent push 핸들러(`AppDelegate.didReceiveRemoteNotification` → `BackgroundTaskManager.handleRefresh`)가 매번 새 SessionDetector로 폴링해 이 문제가 없다 — wake-up 경로는 양 플랫폼을 대조할 것.
- 수정: `ACTION_POLL_NOW`에서 수집 중이 아니면 `startForeground`로 재승격 후 `startCollecting()`. Android 14+ 백그라운드에서는 location(while-in-use) 포함 manifest 타입으로 승격하면 SecurityException이 날 수 있어 `FOREGROUND_SERVICE_TYPE_DATA_SYNC`만으로 승격한다(high-priority FCM은 Android 12+ FGS 시작 제한 예외).
- 진단 보강: 전역 `UncaughtExceptionHandler`가 없어 크래시가 나도 AppLogger에 남지 않았다. `BydStatsApp`에서 크래시 스택을 `FATAL`로 파일에 동기 기록하고, 프로세스 시작 로그를 남긴다.
- 일시 오류 UX: BYD 게이트웨이가 HTML 오류 페이지를 돌려주면 `SerializationException` 원문(`l Unexpected JSON token ...`)이 오류 카드·알림에 그대로 노출됐다. `pollErrorMessage()`로 안내 문구로 바꾸고, FCM이 촉발한 pollOnce 실패는 30초 재시도로 다음 폴링을 앞당긴다.
