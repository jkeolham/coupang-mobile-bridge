# v2.9 실기기 테스트 — 하이트제로 500ml 24캔 (2026-12-13 23:33~23:37 KST)

폰: Z폴드8, `app_version: 2.9`, FCM 등록 `2026-12-13T14:32:11Z`, 큐 pending/leased 0.

## 결론

| 항목 | 결과 |
|---|---|
| `health` | ✅ `app_version: "2.9"` |
| `search` | ✅ `6375335592`, `item_id=vendor_item_id=19355787097`, 23,700원 |
| `product --item-id` (옵션 인자 없음) | ✅ 500ml 24개 페이지 정확 착지 / ⚠️ `price: 237` 단가 오파싱 |
| `product --option "500ml, 24개"` | ❌ 추천상품 클릭(오선택) · `option_selected: true`인데 다른 상품 |
| `cart-add --item-id` (옵션 인자 없음) | ✅ `added: true`, `signals: [cart_api_ok, confirm_text]`, `cart_count: 70`, 4,061ms |

## 실행 원문 (job JSON)

- `job_20261213_233310_0141.json` — product `--item-id` + `--option "500ml, 24개"` → 나랑드사이다 오선택, offerList 이탈
- `job_20261213_233358_0142.json` — + `--vendor-item-id` → `option_not_found`, offerList(`landingType=USED_DETAIL`) 착지, price 13,440
- `job_20261213_233502_0144.json` — `--item-id`만 → 정확 착지, price 237 (100ml당 단가)
- `job_20261213_233604_0145.json` — `--option "500ml, 24캔"` → 1,049ms 만에 나랑드사이다 오선택
- `job_20261213_233631_0146.json` — `cart-add --item-id` → 담기 성공, cart_count 70

## 진단 (코드 근거)

`CoupangWebEngine.kt`의 `OPTION_SELECT_JS`

1. **① 이미 선택 판정 실패** — `.prod-buy-header__title`, `[class*=selectedOption]` 계열만 보고 있어 현재 상세 DOM에서 제목/선택 옵션 줄을 못 찾음(추정). 그래서 곧장 ③목록 클릭으로 내려감.
2. **③ 목록 클릭이 페이지 전역** — 후보가 `li, button, a, label, [role=option]` 전체(`최대 800개`)이고, 옵션 영역·추천 영역 구분이 없음. `matchesText`는 90자 이하 텍스트에 토큰이 다 들어가면 통과하므로 하단 추천 카드 `나랑드사이다 제로, 500ml, 24개 16,200원 (100ml당 135원) 100% (182,003)`가 그대로 걸립니다. 여기에 `a` 링크의 `href`가 **다른 상품번호**인지 검사하지 않아 그 링크를 눌러 버립니다(0141은 offerList로 이탈, 0145는 URL은 그대로지만 DOM이 섞임).
3. **토큰 약화** — `tokensOf()`가 `개|캔|입|매` 접미사를 떼어 `"500ml, 24개"` → `["500ml","24"]`. `24`는 사실상 아무 24개 상품에나 걸립니다.
4. **가드 무력화** — ③에서 추천 카드를 누르면 `option_selected: true`로 반환되므로 `needs_option` 중단이 작동하지 않습니다. 즉 `cart-add --option`은 **다른 상품을 담을 수 있는 상태**입니다(그래서 이번 테스트에서 실행하지 않음).

## v2.10 제안 수정

1. `OPTION_SELECT_JS`에 `product_id`를 함께 넘겨, 후보 요소의 `closest('a[href*="/vp/products/"]')` 안 상품번호가 대상과 다르면 **제외**.
2. ③ 후보를 옵션 컨테이너(`[class*=option]`, `.prod-buy`, 바텀시트)로 한정하고 `[class*=recommend]`·`[class*=carousel]`·`[class*=sibling]`·`[class*=related]` 하위는 제외.
3. ④ "옵션 선택" 열기를 ③보다 먼저 시도(접힌 드롭다운 상품이 이번 케이스).
4. 토큰 매칭을 `500ml` + `24개|24캔` 쌍 단위로 강화(수량 숫자만 남기지 않기).
5. `PRODUCT_JS` 단가 제외에 **뒤쪽** 패턴 추가: `^\s*\(?\s*\d*\s*(g|kg|ml|l|개|매|입)\s*당` — 이번 표기는 `237원 (100ml당)`처럼 단위가 금액 뒤에 붙어 `price: 237`로 잡혔습니다. 또 `top_text` 후보 중 최솟값(237)을 판매가로 고르는 대신 `list_price × (1-할인율)`과 맞는 후보를 우선하는 편이 안전합니다.

## 참고

- `cart_count_before`는 쿠팡 경로에서 `null`(읽지 않음). 담기 전 개수는 확인 불가, 담은 뒤 70.
- 담긴 상품은 `itemId=19355787097`(=500ml 24개) 페이지에서 `장바구니 담기`(`text:add_bar`) 클릭으로 담겼고, 장바구니 화면을 직접 열어 육안 확인하는 수단은 CLI에 없습니다(스크린샷 명령 없음).
