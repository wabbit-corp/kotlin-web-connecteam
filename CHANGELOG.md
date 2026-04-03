# Changelog

## Unreleased

- Add an initial Connecteam client with API-key and OAuth client-credentials support, shared retry/timeout/trace behavior, and raw JSON helpers for account, users, scheduler, jobs, time-clock, webhooks, and attachments.
- Add typed helpers for webhook upserts and the 3-step attachments upload flow, including presigned-upload handling and file finalization.
- Add mock tests covering token caching, authenticated request shaping, scheduler/time-clock endpoints, webhook CRUD, attachment upload, and HTTP error extraction.
- Add time-off helpers for policy types, balances, policy assignments, and request creation/update, plus the current documented payroll-policy (`pay-rule-policies`) endpoints as the stable pay-rates-adjacent surface.
- Add tasks, forms, and onboarding helpers for task boards/tasks/subtasks, form submissions and dropdown question options, and onboarding pack assignment flows.
- Add daily-info note CRUD and the currently documented chat conversation/message helpers, including conversation listing, channel messaging, and private messaging.
- Add job CRUD and resource custom-field helpers, scheduler unavailability and shift-layer helpers, time-clock clock in/out and time-activity helpers, geofence helpers, and custom-field-option updates.
