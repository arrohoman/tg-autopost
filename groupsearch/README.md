# groupsearch

Find and join groups (Sprint 12). This module stays empty: the rules live in `core/domain` (`GroupSearch.kt`: join and
admin request limits, search bot reply parsing), the records in `core/data` (`GroupSearchRepository`), the TDLib calls in
`telegram` (`TelegramGroupSearch`) and the page in `app-desktop` (`FindGroupsScreen`, `GroupSearchService`,
`AdminRequestCard`).
