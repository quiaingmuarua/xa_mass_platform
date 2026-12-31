# XA Mass v5.7.0 · Service points and Seedance video settlement

The forward-upgrade baseline is v5.6.0. Use the verified Runtime ZIP and
follow its DEPLOY.md. Run the deployment dry run before maintenance. Keep
the PostgreSQL 17 binding, Redis scope, original Host and provider identities,
secrets and recovery point. Drain the Usage Writer before switching.

## Upgrade clients and check balances

V20 raises the minimum Runtime contract to 13. Deploy matching clients
with the server. Update integrations to use the new point fields in the
bundled OpenAPI contract, including `amountPoints`, `availablePoints`,
`dailyLimitPoints`, `unitPricePoints` and `expectedAmountPoints`.

Preview balances, adjustments, Key limits and spend, invitation budgets,
Batch Checks quotes and existing charges keep their numeric values. Verify
balances and limits without topping up or replaying purchases. Pending
Batch Checks approvals keep their original quote.

One point represents CNY 1 of service. The numeric model price is the point
price, with no exchange-rate conversion. The channel multiplier determines
the group's consumption price. Historical USD reference values remain
separate from new standard point values.

## Review video access before enabling generation

V21 raises the minimum Runtime contract to 14. Managed XA LLM with qualified
supply, persistent Usage and the wallet supports native Seedance, including
the CheAPI main site and eligible 480p Seedance 2.5 drafts.

Existing video grants start paused for new submissions. Historical pilot
tasks remain unbilled. Review models, prices, group members, Keys, channel
multipliers and group charging mode in **模型服务 → 用户组**. Enable
**允许本组提交视频任务** only for approved groups. Changes take effect
without a restart or deployment user list. Do not generate a video as an
upgrade check.

A reservation reduces available points and counts toward Key soft limits.
The final charge uses actual generation tokens and the accepted tariff.
It may exceed the reservation and leave a negative balance. Review
uncertain submissions and missing usage under **使用情况 → 视频任务**.
Recheck the original account before any audited waiver. Never resubmit
an uncertain creation. Reconcile video debits by task ID and posting day
in **钱包对账**. The three-view business report still covers Messages only.

## Recovery

Earlier binaries cannot serve the upgraded database. Resume interrupted
deployment with the same package and recovery point. After new activity,
prefer forward repair. If a restore is necessary, recover wallet balances,
reservations, Keys, tasks and application receipts together from one
consistent PostgreSQL recovery point. Preserve Redis Runtime data.
