# Nudge: Notification Service Implementation Design (HLD)

Version 5 · High-level design only · Written in plain English so it is easy to read

**How to use this document:** this is the high-level design (the what and the why). The Low-Level Design (LLD) holds the schema, persistence and concurrency contracts, queues, APIs, configuration, and build order. It may show SQL to specify database behavior; the implementation keeps database access behind JPA repositories and uses native SQL only for PostgreSQL-specific atomic operations. They are meant to be given together to whoever builds the system. **If the two disagree, the LLD wins.**

## 1. What are we building?

The application and product name is **Nudge**. We are building Nudge as a **notification service that other people can use**.

A client (any app or company) sends us a simple request: “Please send this message to this person.” They also tell us the way to send it (email, SMS, or push),  we then pick the right provider (SendGrid, Twilio, FCM, and so on), send it, and tell the client what happened.

The client never talks to SendGrid or Twilio. They only talk to us.

**Real-life example:** A food delivery app wants to send an SMS saying “Your order is on the way.” They call our API once. We figure out which SMS provider is best right now, send it, and later tell them “delivered”.

### What we promise to clients

- **One simple API** for every kind of notification.
- **We pick the provider.** The client only says what they need, like “SMS, urgent, to India”.
- **Reliable.** If one provider is down, we try another.
- **Safe.** Every client is separated from every other client.
- **Fair.** Limits stop one client from hurting the others.

### What this document does NOT cover (yet)

- Code-level design (classes, method names, exact SQL). That is LLD, and we do it later.
- Billing and payments.
- A fancy dashboard design.

---

## 2. Words you will see

| Word | Plain meaning |
| --- | --- |
| **Tenant** | One client account. Every client is a tenant. |
| **API key** | A secret password that a client’s server sends with each request. |
| **Provider** | The company that really delivers the message (SendGrid, Twilio, FCM). |
| **Channel** | The type of message: email, SMS, or push. |
| **Queue** | A waiting line for jobs. We drop jobs in, workers pick them up. |
| **Worker** | A background program that takes a job from the queue and sends it. |
| **Webhook** | A call that one server makes to another when something happens. |
| **Idempotency key** | A unique label on a request so that sending it twice does not send two messages. |
| **Rate limit** | A cap on how fast a client can call us (for example, 50 requests per second). |
| **Quota** | A cap on how much a client can send in total (for example, 10,000 per month). |
| **Dead-letter queue** | A box where jobs go when they failed too many times, so a human can look at them. |
| **Router** | The piece of code that picks which provider sends each message. The client never chooses. |
| **Circuit breaker** | A fuse for providers. If one keeps failing, we stop sending to it for a short time, then test it again. |
| **Priority** | How urgent a message is: HIGH, NORMAL, or LOW. It decides which queue the message waits in. |
| **Template** | A message with blanks, like “Hi {{name}}, your OTP is {{otp}}”. |
| **Template version** | One frozen copy of a template. To change a template, you make a new version. |
| **Sender identity** | The “From” the person sees, like noreply@you.com or an SMS sender name. The client must prove they own it. |
| **Outbox** | A small table in the database. In the same step that saves a notification, we save a “put this job on the queue” note there, so a crash can never lose the job. |
| **Publisher** | A loop inside every API pod. It reads the outbox and puts the jobs on the queue. |
| **Backoff and jitter** | Backoff means waiting longer after each failed try (1s, 5s, 30s). Jitter adds a small random change, so thousands of retries do not all hit at the same moment. |
| **Notification ID** | Our own ID for a notification. It is made by us, unique, and used in queue messages, provider tags, logs, and callbacks. |
| **Claim and lease** | A worker takes ownership of a job for 60 seconds. If it does not finish, the lease runs out and the job can be taken again. |
| **Attempt** | One try at sending. A retry is a new attempt. |
| **Janitor** | A small loop in every API pod. It finds stuck rows and moves them on, using safe conditional updates. |
| **Inbox** | Where we save provider and client events before we reply, so a crash never loses them. |

---

## 3. The big picture

Here is the whole system on one page.

```
   Client App (their server)
            |
            |  POST /v1/notifications  + API key
            v
   +-----------------------+
   |     Load Balancer     |  1. receives every request first
   |   (the traffic cop)   |  2. sends it to one healthy API pod
   +-----------+-----------+
               |
               v
   +-----------------------+
   |   API Gateway pods    |  1. check API key
   |  (many identical      |  2. check rate limit + quota
   |   copies)             |  3. check the request is valid
   +-----------+-----------+  4. save notification + outbox row
               |              5. reply "202 Accepted" fast
               |  (one database commit. The API never
               v   touches the queue.)
   +-----------------------+
   |      PostgreSQL       |  tenants, keys, notifications,
   |  (the source of truth)|  outbox, attempts
   +-----------+-----------+
               ^
               |  reads new outbox rows
   +-----------+-----------+
   |       Publisher       |  runs inside every API pod
   +-----------+-----------+
               |  publishes, then waits for RabbitMQ to confirm
               v
   +-----------------------+
   |        Queue          |
   |  (3 priority lines)   |
   +-----------+-----------+
               |
               v
   +-----------------------+        +------------------+
   |     Worker pods       |        |      Redis       |
   |  (many identical      |        | rate limits,     |
   |   copies)             |        | key cache,       |
   |  1. pick a provider   |        | provider health  |
   |     (Router code)     |        +------------------+
   |  2. call the provider |
   |  3. retry if it fails |
   |  4. save status in DB |
   +-----------+-----------+
               |
               v
   +-----------------------+
   |   Provider Adapters   |
   +-----------+-----------+
               |
               v
        SendGrid / Twilio / FCM / ...
               |
               |  delivery result (webhook)
               v
   +-----------------------+
   |   Webhook Receiver    |--> updates status in DB
   |  (runs inside the API |
   |   pods, behind the LB)|
   +-----------+-----------+
               |
               v
   Webhook Sender --> tells the client “delivered / failed”
```

**How to read it:** the load balancer sees every request first and hands it to one API pod. Each pod does all the checks on its own, so any pod can take any request. Workers pull jobs from the queue by themselves, so they do not need a load balancer. Section 9 explains how this works with many pods. The API never puts a job on the queue itself. It saves the notification and an outbox row in one step, and a publisher moves the job to the queue (see 5.10).

**The one idea to remember:** the API is fast and only takes the order. The slow work (talking to providers) happens later, in the background. This is why the API can answer in milliseconds.

---

## 4. The main parts

### 4.1 API Gateway (the front door)

What it does: checks who you are (authentication), checks what you are allowed to do and that you are not sending too much (authorization, rate limit, quota), checks your request is valid, saves it, and replies right away. A valid request must say its channel (email, SMS, or push) and carry what that channel needs. If not, we reject it. In this plan, “API Gateway” means our own API app, the Spring Boot service with the auth filter. We do not run a separate gateway product.

What it does NOT do: it never talks to a provider. Ever. That is the worker’s job.

### 4.2 Queue (the waiting line)

Holds jobs until a worker is free. If providers are slow or down, jobs wait safely instead of being lost.

We use **RabbitMQ**, with one queue for each priority: **high**, **normal**, and **low**. Each priority has its own dedicated worker threads in every worker pod (for example 4 for high, 4 for normal, and 2 for low), so a backlog in one queue cannot block another. Priority only matters when jobs are waiting. If workers keep up, nothing waits and nothing needs sorting.

A client cannot mark everything `HIGH`. Each plan has a limit on how many high-priority sends it gets.

Jobs do not reach the queue straight from the API. They go through the **outbox** (see 4.12 and 5.10), so a crash can never lose a job.

### 4.3 Workers (the doers)

Pick a job, ask the Router which provider to use, send through that provider, and save the result. If it fails, they retry or switch provider.

### 4.4 Router (the brain)

Decides **which provider** to use for each notification. It is a piece of code inside every worker, not a separate server. We cover this in detail in section 6.

### 4.5 Provider adapters (the translators)

Every provider has a different API. An adapter hides that. Our workers say “send this message” to an adapter, and the adapter knows how to talk to that one provider.

**Why this matters:** adding a new provider later means writing one new adapter. Nothing else changes.

### 4.6 Webhook Receiver and Webhook Sender

- **Receiver:** providers call us to say “this email bounced” or “this SMS was delivered”. We update the status.
- **Sender:** we call the client to pass on the news.

### 4.7 Database and cache

- **PostgreSQL** is the source of truth: tenants, API keys, every notification and its status.
- **Redis** is for fast things: rate limit counters, a cache of API keys, and provider health scores.

### 4.8 Dashboard (minimal, in the MVP)

A simple website where a client can create API keys, see their usage, and look at delivery logs. Humans log in here with a normal login (email and password, or Google). API keys are NOT used here.

### 4.9 Load balancer (the traffic cop)

It stands in front of all the API pods. Every request from outside reaches it first. It picks one healthy API pod and passes the request along. It knows nothing about API keys or tenants. It only spreads the traffic and skips pods that are not healthy.

On your laptop this is Nginx. In the cloud it is the cloud load balancer or the Kubernetes Ingress. HTTPS usually ends here. Workers do not need a load balancer, because they pull jobs from the queue themselves (see section 9).

### 4.10 Templates (versioned messages)

A template is a message with blanks, like “Hi {{name}}, your OTP is {{otp}}”. A client saves a template once, then sends with just the template name and the values.

There are two layers: the **template** (the name, like `welcome-email`) and its **versions** (v1, v2, v3, each with the real content). A published version never changes. To edit, you make a new version. Every notification remembers which version it used. More in sections 5.9 and 7.

### 4.11 Sender identity (sending as the client)

This is the “From” that the person sees. For email, it is an address on the client’s own domain, like `noreply@you.com`. For SMS, it is a sender name or a phone number. A client must prove they own it before we let them send from it. Until then we use our shared sender, and the client can write their brand into the message. More in section 5.8.

### 4.12 Outbox and publisher (never lose a job)

Saving to Postgres and putting a job on RabbitMQ are two different systems, so a crash can land between them. To fix this, the API saves the notification and a row in an `outbox` table in **one database transaction**. Both are saved, or neither is. A **publisher** (a loop that runs inside every API pod) reads new outbox rows, puts the jobs on RabbitMQ, and marks the rows as published. More in section 5.10.

---

### 4.13 API contract (summary)

All client endpoints live under `/v1` and need an API key. Provider callbacks have their own signed endpoint.

| Method and path | What it does |
| --- | --- |
| `POST /v1/notifications` | Send one notification. Returns `202` with our notification ID. Needs an idempotency key (header `Idempotency-Key`). |
| `GET /v1/notifications/{id}` | Current status, plus attempt history. Sensitive messages show a masked body. |
| `POST /v1/notifications/{id}/cancel` | Cancel. Works only while the status is QUEUED. |
| `POST /v1/templates` | Create a template, with draft version 1. |
| `POST /v1/templates/{name}/versions` | Create a new draft version. |
| `POST /v1/templates/{name}/versions/{n}/publish` | Publish a version. It is frozen after this. |
| `POST /v1/senders` | Request a sender identity (email domain or SMS sender). |
| `GET /v1/senders/{id}` | Verification status, and the DNS records to add. |
| `POST /v1/webhooks` | Register a webhook URL. Returns the signing secret once. |
| `POST /v1/provider-callbacks/{provider}` | Internal. Receives delivery events from providers. Signature is checked. |

**Errors.** Every error has a code, a message, and a request ID.

| Code | Meaning | What the client should do |
| --- | --- | --- |
| `400` | Bad request: wrong shape, unknown channel, missing template variable | Fix the request. Do not retry. |
| `401` | Bad or revoked key | Check the key. Do not retry. |
| `403` | The plan does not allow it (channel, or high-priority cap) | Change the plan or the request. Do not retry. |
| `409` | Same idempotency key, different body | Use a new key. |
| `429` | Rate limit or quota reached | Wait for `Retry-After`, then retry with the same key. |
| `503` | Our side is unhealthy (for example, Postgres is down) | Retry with the same key and backoff. |

**Client webhook events.** Each event has `event_id` (unique), `type` (for example `notification.sent`, `notification.delivered`, `notification.failed`), `notification_id`, `status`, `reason` (if any), and `occurred_at`. Each request is signed with an HMAC header. Clients should de-duplicate on `event_id`.

## 5. Workflows

This is the most important section. Each workflow is a story from start to end.

### 5.1 Workflow: A new client signs up

1. A person creates an account on our website. A new **tenant** is created.
2. They click “Create API key”.
3. We generate a long random secret, like `ntf_live_9f8a2c...`.
4. We save **only a hash** of it in the database (never the real key).
5. We show the real key **one time** on screen. They must copy it.
6. They also set a **webhook URL** if they want delivery updates.
7. We give them a default plan: for example, 100 requests per minute and 1,000 notifications per month.

**Why show the key only once?** Because we do not have it. We only keep the hash. If they lose it, they create a new one.

### 5.2 Workflow: A client sends a notification (the happy path)

**Example request:**

```
POST /v1/notifications
Authorization: Bearer ntf_live_9f8a2c...

{
  "channel": "sms",
  "to": "+919876543210",
  "priority": "high",
  "message": "Your OTP is 482913",
  "idempotency_key": "order-8841-otp"
}
```

**What happens, step by step (the load balancer has already handed the request to one API pod):**

1. **Check the key.** Hash it, look it up (Redis first, then Postgres). Not found? Reply `401`.
2. **Check the limits.** Too fast? Reply `429`. Monthly quota used up? Reply `429` or `403` with a clear message.
3. **Check the request.** The request must say its channel (email, SMS, or push) and carry what that channel needs. We never guess the channel. If a template or sender is named, it must exist and be ready (a published template version, a verified sender). Missing phone number? Unknown channel? Bad format? Reply `400` and say exactly what is wrong. Nothing is queued. Deeper checks (is this number really valid? is this person on a do-not-contact list?) happen later in the worker, which marks the notification FAILED with a clear reason.
4. **Check for duplicates.** Have we seen `order-8841-otp` from this tenant before? If yes, return the earlier result. Do not send again.
5. **Save it** in the database with status `QUEUED`.
6. **Save an outbox row in the same transaction: “put a job on the queue for this priority (high, normal, or low)”.**
7. **Reply `202 Accepted`** with an ID:

```
{ "id": "ntf_01HZX...", "status": "queued" }
```

8. **The publisher puts the job on the queue, and a worker picks it up.** It asks the Router for a provider, calls it, and sets the status to `SENT`.
9. **Later, the provider says “delivered”.** We set `DELIVERED` and call the client’s webhook.

**Status life of one notification:**

```
QUEUED --> CLAIMED --> SENDING --> SENT --> DELIVERED (see 5.13)
                  \         \--> BOUNCED / FAILED
                   \--> FAILED (after all retries)
```

### 5.3 Workflow: How the Router picks a provider

The worker asks: “For this notification, which provider should I use?”

The Router thinks in three steps:

1. **Who can do this?** The channel comes from the request, so we never guess it. Make a list of providers that support that channel and country, and where this tenant’s sender is verified. For SMS to India, that could be Twilio, MSG91, and so on.
2. **Who is healthy right now?** Remove any provider that is failing a lot or is rate limiting us. Redis keeps a live health score.
3. **Who is best?** Rank the rest by what matters for this message: cost, speed, delivery quality. An OTP wants the fastest. A marketing email wants the cheapest.

The winner goes first. The next best is kept as the **backup**.

Section 6 explains in detail how the Router scores providers.

### 5.4 Workflow: The provider fails

Things go wrong. This is how we handle it. The exact waits depend on the priority (see 5.12).

**Case A: A short problem (timeout, “try again later”, provider returns a 5xx error)**

1. Retries follow the rules in 5.17. Each retry is a new claim, not an immediate resend.
2. When the limits run out, the notification is marked FAILED with the reason RETRIES\_EXHAUSTED, and the client is told.
3. With one provider at the start, switching provider just means trying again. Later, the backup from the Router is used after a clear error.

**Case B: A permanent problem (invalid phone number, email address does not exist)**

1. Do NOT retry. It will never work.
2. Mark the notification `FAILED` with a clear reason.
3. Tell the client through the webhook.

**Case C: Everything failed**

1. Move the job to the **dead-letter queue**.
2. Mark `FAILED`.
3. Raise an alert for us.

**Rule of thumb:** retry what can heal, stop what cannot.

### 5.5 Workflow: Delivery news comes back

1. The provider calls our webhook endpoint: “message X was delivered”.
2. We **verify the call is really from the provider** (they sign their webhooks, and we check the signature).
3. We find the notification, update its status, and save the time.
4. We call the **client’s** webhook URL with the news.
5. If the client’s server is down, we retry that webhook with backoff (see 5.12).

### 5.6 Workflow: A client key leaks

1. The client opens the dashboard and clicks “Revoke” on that key.
2. We mark the key as revoked in Postgres **and delete it from the Redis cache**.
3. From that moment, the key gets `401`.
4. They create a new key and update their server.

**Good practice:** let a tenant have more than one active key. Then they can add a new key first, switch their server over, and revoke the old one with no downtime.

### 5.7 Workflow: A client hits their limit

- **Rate limit hit** (too many requests per second or minute): reply `429 Too Many Requests` with a `Retry-After` header. The client waits and tries again.
- **Quota hit** (monthly total used up): reply with a clear error that says the quota is used up. Nothing is queued.

### 5.8 Workflow: A client sets up their own sender

By default we send from our shared sender. A client who wants messages to come from **their own name** sets up a sender identity. Example: you.com wants email to come from `noreply@you.com`.

**Email:**

1. you.com adds their domain, `you.com`, in the dashboard.
2. We ask our email provider to set up that domain. The provider gives us a few DNS records (SPF and DKIM).
3. We show those records to you.com.
4. They add the records at the place where they manage their domain.
5. We check (every so often, or when they click “Verify”) whether the records are there.
6. When they are, the sender becomes `VERIFIED`, and `noreply@you.com` can be used.

**SMS:**

1. The client asks for a sender name (like `YOUCOM`) or a number, and gives their business details.
2. In countries that require it, we register it with the provider or the regulator. This can take days or weeks. The status is `PENDING`.
3. When it is approved, the status becomes `VERIFIED`.

**Why prove ownership?** Without proof, anyone could send mail pretending to be you.com. That is called spoofing, and it would get **our** provider account banned.

**Until a sender is verified,** we send from our shared sender. The client can write their brand in the text, like “You.com: your code is 482913”.

**Watch out:** a verified sender lives at one provider. So the Router can only use providers where that tenant’s sender is verified (see section 6). When we add a second email provider, every client has to verify again there.

### 5.9 Workflow: A client creates and uses a template

1. The client creates a template: a name, the channel, and the content with blanks, like `Hi {{name}}, welcome!`. This is version 1, a draft.
2. They preview it with sample values.
3. They **publish** it. Version 1 is now frozen.
4. To change it, they create version 2 as a draft, edit it, and publish it. Version 1 stays exactly as it was.
5. To send, the request names the template and gives the values:

```
POST /v1/notifications
Authorization: Bearer ntf_live_9f8a2c...

{
  "channel": "email",
  "to": "priya@example.com",
  "priority": "normal",
  "template": "welcome-email",
  "version": 3,
  "variables": { "name": "Priya" },
  "sender": "noreply@you.com",
  "idempotency_key": "signup-5521-welcome"
}
```

`version` and `sender` are optional.

6. If the request does not say a version, we use the latest published one. Either way, **we fix the version when we accept the request** and save it on the notification.
7. We check that every blank has a value. The worker fills in the blanks and sends.

**Why this helps:**

- We can always say which wording a person received.
- We can compare delivery results between versions.
- Rolling back means pointing the template back at an older published version. Published versions are never edited.
- In countries that need registered SMS templates, each SMS version needs its own approval. A new version cannot be used until it is approved.

### 5.10 Workflow: The outbox (from database to queue)

**The problem:** saving to Postgres and putting a job on RabbitMQ are two different systems. A pod can crash between the two. Then the notification exists, but no job exists, and nothing will ever send it.

**Example:** at 10:00:00 the API saves an OTP notification as `QUEUED`. At 10:00:00.1 the pod crashes. The client times out and sends the request again. Their idempotency key finds the first row, so nothing new is queued. The OTP is stuck forever.

**The fix:** the API never touches the queue.

1. In **one transaction**, the API saves the notification and a row in the `outbox` table. Both are saved, or neither is.
2. The API replies `202`.
3. A **publisher** (a loop inside every API pod) reads the outbox rows that are not published yet.
4. It puts each job on the right priority queue and waits for RabbitMQ to confirm.
5. Only then does it mark the row as published.

```
API pod:    [one transaction]  save notification + outbox row -> commit -> reply 202
Publisher:  read unpublished outbox rows -> publish to RabbitMQ -> wait for confirm -> mark published
```

**Pitfalls and how we manage them:**

| Pitfall | What goes wrong | How we manage it |
| --- | --- | --- |
| Duplicate publishing | The publisher publishes, then crashes before marking the row. The next run publishes it again. | The worker claim (`QUEUED` to `CLAIMED`) makes a duplicate harmless. The notification ID is the message ID. |
| Many pods, one outbox | Two publishers grab the same rows. | Use Postgres `FOR UPDATE SKIP LOCKED`. Each pod takes different rows, and none waits for another. |
| Marked done too early | We mark the row published, but RabbitMQ never got the job. | Use RabbitMQ publisher confirms, and mark the row only after the confirm arrives. Queues are durable, and messages are persistent. |
| Delay | Polling adds a wait, and an OTP should not wait. | Poll every 100 ms for high priority, 500 ms for normal, and 2 seconds for low. Every priority uses the same outbox path, with no special fast path. |
| The table grows forever | Published rows pile up. | A cleanup job deletes rows older than about a day. An index covers only the unpublished rows, so scanning stays cheap. |
| A row that never publishes | A bad row fails again and again. | Count the attempts. After about 10, mark the row failed and alert. |
| Silent breakage | The publisher stops and nobody notices. | Alert on the age of the oldest unpublished row (for example, over 30 seconds). |
| Order is not guaranteed | With many publishers, rows go out in a mixed order. | We do not need strict order. Priority queues reorder things anyway. |

**What happens to the old recovery job?** It is replaced by the janitor (see 5.16). The “stuck in QUEUED” case is covered by the outbox. The “stuck in SENDING” case is covered by the janitor, which retries after the wait for that priority, unless the limits are used up.

### 5.11 Workflow: Duplicates (where they can happen, and what we do)

Exactly-once delivery is not possible in distributed systems. We aim for **at least once, plus de-duplication**, so a double send is rare. A request can be duplicated at six places:

```
Client --(1)--> API --(2)--> Queue --(3)--> Worker --(4)--> Provider
Client <--(6)-- our webhook sender <--(5)-- provider webhooks
```

| # | Where | Example | What we do |
| --- | --- | --- | --- |
| 1 | Client to API | The client times out after 5 seconds and sends the OTP request again, but the first one had worked. | The idempotency key. A unique rule on tenant plus key in Postgres decides. The second request gets the first answer (same ID), and nothing new is queued. Two at the same instant: the database lets one insert win. Same key with a different body: reply `409`. We keep keys for 24 hours. No key means no protection, so we tell clients to always send one. |
| 2 | API to queue (through the outbox) | The publisher publishes a job, then crashes before marking the row, so the job is published twice. | Harmless because of step 3. The notification ID is the message ID. |
| 3 | Queue to worker | RabbitMQ delivers at least once. A worker dies before acknowledging, so the job comes back. Or two copies exist. | A **claim**: one atomic update from `QUEUED` to `SENDING`, only if the status is still `QUEUED`. If no row changes, someone else has it, so skip. Acknowledge the job only after the result is saved. |
| 4 | Worker to provider (the real hole) | The Twilio call times out, but the SMS was actually sent. We retry, and the person gets two texts. | Save the attempt first, with our own reference ID, and pass it to the provider where it allows. After a timeout, check the message status by that ID before retrying. Use the provider’s idempotency key if it has one (not all do). Switch to a backup provider only after a clear error reply, never after a timeout. A rare double send can remain. For OTPs we accept it, because twice is better than never. For low priority we wait and check first. |
| 5 | Provider webhooks | “Delivered” arrives twice, or before “sent”. | Store the provider’s event ID with a unique rule, and let the status only move forward. The second event changes nothing, and we do not tell the client twice. |
| 6 | Our webhook to the client | The client’s server was slow, so we retried, but it had already processed the first one. | Every event carries a unique `event_id`, and we tell clients to de-duplicate on it. We stop retrying on any `2xx`. |

**Four rules cover it:**

1. A unique key at the door.
2. An atomic claim in the worker.
3. Status only moves forward.
4. Events de-duplicated by ID.

### 5.12 Workflow: Retries (where, when, and how much)

The same six places, now for retries:

| # | Who retries | When | How much |
| --- | --- | --- | --- |
| 1 | The client | Timeout, `429`, or `5xx` | Same idempotency key, and wait for `Retry-After`. Never retry `400`, `401`, or `403`. |
| 2 | Publisher to queue | RabbitMQ is down or does not confirm | The row stays in the outbox. The publisher tries again on its next loop, with a longer wait if RabbitMQ stays down. After about 10 failed attempts, the row is marked failed and we alert. |
| 3 | Queue to worker | A worker died, or hit a temporary error | The job comes back after a short delay, with a cap on redeliveries (for example, 5). Then it goes to the dead-letter queue. |
| 4 | Worker to provider | Timeout, `5xx`, or a provider `429` | By priority (see below). |
| 5 | Provider to us | We did not answer with `2xx` | The provider’s own schedule. We just reply `2xx` quickly. |
| 6 | Us to the client | The client’s server does not answer `2xx` | About 6 tries over 24 hours (1 min, 5 min, 30 min, 2 hours, 6 hours, 24 hours). |

**The main one: worker to provider.**

Retry only what can heal: timeouts, network errors, provider `5xx`, and a provider `429` (wait as long as they say).

Do not retry what cannot heal:

- An invalid number or email: mark it `FAILED` with a reason. No retry.
- Bad credentials (`401`): this is our problem. Raise an alert and open the circuit breaker.

The waits and limits for each priority are in 5.17. They replace the first version of this table.

With one provider at the start, “switch provider” just means try again. A client can send `expires_at` to set its own give-up time.

**How to do it well:**

- **Add jitter** (a random change of plus or minus 25%), so thousands of retries do not hit at the same moment.
- **Never sleep inside a worker.** A job that must wait goes back through the outbox with a delay (see the LLD, sections 9.5 and 11).
- **When the circuit breaker is open,** jobs are deferred and wait, instead of hammering a dead provider.
- **Out of retries:** move the job to the dead-letter queue, mark it `FAILED` with the reason `RETRIES_EXHAUSTED`, and tell the client.
- **The quota counts once per notification,** not once per attempt. Clients are not charged for our retries.

**Example (a high-priority OTP):**

- 10:00:00, Twilio returns `503`.
- 10:00:01, `503` again.
- 10:00:04, the third try works. The status is `SENT`, and the client sees one SMS.
- A bad number would have been `FAILED` on the first reply, with no retries.

---

### 5.13 Workflow: The states of a notification

Each notification moves through a few steps. One try at sending is called an **attempt**. Inside one attempt, the steps only move forward. A retry starts a new attempt, so the notification can go back to `QUEUED`. DELIVERED and FAILED are final. The exact allowed moves are in the LLD.

```
QUEUED --> CLAIMED --> SENDING --> SENT --> DELIVERED
                          |          |
                          |          +--> FAILED (provider reports a problem)
                          +--> FAILED (clear rejection, or retries used up)

Back to QUEUED (a retry):
  CLAIMED  + lease ran out after 60s    -> nothing was sent, safe to retry
  SENDING  + no answer after the wait   -> we do not know, so we retry
```

| State | What it means | Who sets it | How long it may stay | If it stays too long |
| --- | --- | --- | --- | --- |
| QUEUED | Waiting for a worker | API (through the outbox), or the sweeper | Until a worker takes it | Alert. The outbox should keep this short. |
| CLAIMED | A worker took it, but has not called the provider yet | Worker, with a lease of 60 seconds | 60 seconds | Sweeper puts it back in QUEUED. Safe, because nothing was sent. |
| SENDING | We are calling the provider, or we do not know the outcome yet | Worker, right before the call | High 10s, Normal 60s, Low 5 min (see 5.17) | Sweeper retries, if the limits allow it. A rare duplicate is possible. |
| SENT | The provider accepted it (`202`) and gave us its message ID | Worker, after the `202` | No limit | Never retried. We wait for the callback. The sweeper can ask the provider after 1 hour. |
| DELIVERED | Final success | Provider callback | Final | None |
| FAILED | Final failure, with a reason | Provider callback, a clear rejection, or retries used up | Final | None |

**The main rule:** we retry only when we have no sign at all that the provider got the message. A slow callback is not a reason to retry. SMS receipts can take minutes, or never come, and a retry then texts the person twice.

**Notification status is taken from its attempts.** `DELIVERED` wins if any attempt was delivered. `FAILED` is shown only when no attempt is still in progress. Each callback is linked to its attempt by the tag we put on the send (our notification ID and attempt number), with the provider message ID as a backup. Provider evidence always wins: if a callback shows the provider has the message, the notification moves to SENT or DELIVERED even while a retry is queued, and that retry is skipped.

### 5.14 Workflow: The worker, step by step

The worker never retries inside itself. Every retry goes back through the queue and the state rules above. That keeps all the counting in one place.

```
Worker                       Postgres                         Provider
  |-- claim: QUEUED -> CLAIMED, lease 60s ->|
  |   (0 rows changed? someone else has it: skip and ack)
  |-- one transaction: write attempt row + status SENDING, commit -->|
  |-- send, tagged with notification ID and attempt ID ---------------->|
  |<-- 202 + provider message ID ------------------------------------------|
  |-- save attempt SENT + provider message ID ->|
  |-- ack the job (only now) ---------------------->|
```

**What the worker does with each answer:**

1. **The claim fails** (another worker has it, or the status changed). Skip it and ack the job.
2. **Attempt limit or give-up time passed. (The worker also runs the deep checks here: suppression list, tenant still active, sender still verified, recipient valid. A failed check marks the notification FAILED with that reason.)** Mark `FAILED` with `RETRIES_EXHAUSTED`, then ack.
3. **`202` (accepted).** Save `SENT` and the provider message ID, then ack.
4. **A clear rejection** (bad number, bad request, `4xx`). Mark `FAILED` with the reason. No retry.
5. **`429` (too many requests)**`, a provider login error, or no healthy provider right now. Nothing was accepted, so it is safe. Put the job back to QUEUED after a delay. This does not count as an attempt, and a separate cap on deferrals stops endless loops. A login error also raises an alert and opens the circuit`.
6. **Timeout, `5xx`, or a network error.** We do not know the outcome. Leave the status as `SENDING`, save it, then ack. The sweeper handles the rest.

**Order matters:** the attempt row and `SENDING` are saved **before** the call, so a crash always leaves evidence. The job is acked **after** the result is saved, so a crash before that means the job comes back and gets safely skipped or handled again.

### 5.15 Workflow: Provider callbacks (delivery news)

1. The provider calls our webhook endpoint.
2. We check its signature. If it is wrong, we reject it.
3. We save the raw event to an **inbox table**, with the provider's event ID as a unique key. A repeat of the same event is ignored by that unique key.
4. We reply `2xx` **only after** the save. If we crash before the save, the provider sees no `2xx` and sends the event again.
5. A worker processes the inbox row. It finds the attempt by the tag on the send (our notification ID and attempt number, with the provider message ID as a backup), moves the attempt forward (never backward), and updates the notification status.
6. If the new status is `DELIVERED` or `FAILED`, we queue the client webhook through the outbox.

Example: the callback `delivered` arrives twice. The second one finds the same event ID and does nothing. If `delivered` arrives before `sent`, the status jumps to `DELIVERED`, and the late `sent` cannot move it back.

### 5.16 Workflow: The janitor (every pod runs it)

The janitor is a small loop that runs inside every API pod, every 10 seconds. There is no leader and no lock. Any pod can do the work, because every change is a conditional update: it only works if the row is still in the state the janitor saw. If another pod already changed the row, the update changes 0 rows and the pod skips it. Rows are picked with `FOR UPDATE SKIP LOCKED`, so pods never wait on each other.

Every notification that is not final has a time called stuck\_after. The janitor looks at rows where that time has passed. What it looks for:

- **QUEUED for too long** (the message may have been lost in RabbitMQ): add a new outbox row, so the job is published again. If the give-up time has passed, mark it FAILED with `EXPIRED`.
- **CLAIMED with an expired lease:** back to QUEUED, with an outbox row so it is published again.
- **SENDING past its wait, with no callback:** if the limits allow it, back to QUEUED, plus an outbox row. If not, mark it FAILED with `RETRIES_EXHAUSTED`.
- **SENT for more than 1 hour with no final status:** ask the provider about its message ID, where the provider allows it. If there is an answer, update the status. If not, leave it as SENT.
- **Old outbox and inbox rows:** delete them after the retention window (see 7.4).

The janitor never sends anything itself. It only changes rows and, where needed, adds an outbox row. The normal worker flow does the sending.

### 5.17 Retry limits (one counter per notification)

There is one counter on the notification row: `attempts`. It goes up by 1 each time a worker claims the notification. A claim that ends in a deferral (a throttle, a provider login error, or no healthy provider) is refunded, so only real tries count. A separate counter, deferrals, is capped at 50, and the give-up time always applies. Each priority has its own limits:

| Priority | Max attempts | Wait when the outcome is unknown | Give up after |
| --- | --- | --- | --- |
| High (OTP) | 3 | 10 seconds | 2 minutes |
| Normal | 5 | 60 seconds | 1 hour |
| Low (newsletter) | 6 | 5 minutes | 24 hours |

- A notification stops at whichever comes first: the max attempts, or the give-up time.
- Waits get a random change of plus or minus 25% (jitter), so many retries do not hit the provider at the same moment.
- Counting claims (not only provider calls) also stops a bad job that crashes workers from looping forever.
- These waits **replace** the wait table in 5.12.
- Clients are not charged for our retries. The quota counts once per notification.

**Example (high-priority OTP):** claim 1, call times out, status `SENDING`. After 10 seconds the sweeper queues claim 2. The provider's callback for attempt 1 arrives first with `DELIVERED`. The notification is `DELIVERED`, and the sweeper does nothing more.

### 5.18 Workflow: Every place a response can be lost

| # | What gets lost | What we do | Possible side effect |
| --- | --- | --- | --- |
| 1 | Our `202` never reaches the client | The client retries with the same idempotency key, and gets the first result | None |
| 2 | Crash after the database commit, before the reply | Same as 1. The notification and outbox row are already saved. | None |
| 3 | RabbitMQ gets the job, but the confirm is lost | The publisher publishes again. The claim makes the second copy skip. | A duplicate job, harmlessly skipped |
| 4 | Worker dies after `CLAIMED`, before calling the provider | Lease runs out. The sweeper queues it again. | A delay of up to 60 seconds |
| 5 | Worker calls the provider, and the call times out | Status is `SENDING`. Wait by priority, then retry if no callback came. | **A rare duplicate** |
| 6 | Provider accepted it, but the worker crashed before saving `SENT` | Same as 5. The callback, if it comes, moves the attempt forward and stops the retry. | **A rare duplicate** |
| 7 | Result is saved, but the ack to RabbitMQ is lost | The job comes back, the claim fails, and it is skipped | None |
| 8 | No callback ever arrives | Status stays `SENT`. The sweeper can ask the provider after 1 hour. | The final status may stay unknown |
| 9 | We got the callback, but crashed before saving it | We reply `2xx` only after saving to the inbox. No save means no `2xx`, so the provider resends. | None |
| 10 | Our webhook to the client is lost, or the client is down | Retry for 24 hours with the same `event_id`. The client de-duplicates, or polls the status API. | The client may see an event twice |
| 11 | Two sweepers run at once | Conditional updates, so every pod can run the janitor safely | None |
| 12 | Postgres is down | The API returns `503`. The client retries with the same key. Nothing is half-saved, because each step is one transaction. | The client waits |

**How to read it:** nothing accepted is ever lost. The only real duplicate risk is rows 5 and 6, and those only happen when we cannot know whether a provider got the message.

## 6. The Router: how we pick a provider (our “auto mode”)

Think of the **“auto” option in GitHub Copilot**. You just ask your question, and behind the scenes it picks which model should answer. You never choose.

Our **Router** does the same for providers. The client only says what they want to send. The Router quietly picks the provider. The client never needs to know whether it was SendGrid or someone else.

**There is no LLM anywhere in this service.** The Router is plain code with simple rules and scores. That makes it fast, free, and predictable: the same input gives the same answer.

### 6.1 What the Router looks at

**From the request (the client tells us):**

- The channel: email, SMS, or push.
- The priority, for example `high` (an OTP), `normal`, or `low` (a newsletter).
- The country of the recipient (for SMS, we read it from the phone number).

**From our own live data (we know it ourselves):**

- Is each provider healthy right now? (Redis keeps this.)
- How much does each provider cost?
- How fast is each provider usually?
- How close are we to each provider’s own limit?

### 6.2 What the Router gives back

A short ranked list: **first choice, then backups.** The worker tries the first one. If it fails in a way that can heal, the worker moves down the list (see 5.4).

### 6.3 The three steps

1. **Filter: who can do this?** Keep only providers that support this channel and this country, and where this tenant has a verified sender (see 4.11). A provider that cannot send SMS to India is out. If nobody is left, the notification is marked `FAILED` with the reason “no provider available”. We do not retry.
2. **Filter: who is healthy?** Drop providers that are failing too much or are close to their own limit.
3. **Score: who is best?** Give each remaining provider a score and sort them.

The score mixes three things: **speed, cost, and delivery quality** (how often messages really arrive). The priority decides how much each one counts:

| Priority | What counts most | Example |
| --- | --- | --- |
| High | Speed and delivery quality | OTP, login code |
| Normal | A balance of all three | Order updates |
| Low | Cost | Newsletter, promotion |

### 6.4 Example

An **OTP by SMS to India** arrives. The priority is `high`.

| Provider | Can send SMS to India? | Healthy? | Speed | Cost | Result |
| --- | --- | --- | --- | --- | --- |
| A | Yes | Yes | Fast | High | **First choice** (speed counts most) |
| B | Yes | Yes | Medium | Low | Backup |
| C | Yes | No (failing 40% of sends) | Fast | Medium | Removed |
| D | No | Not checked | Not checked | Not checked | Removed |

Now a **weekly newsletter by email** arrives. The priority is `low`, so cost counts most. The cheapest healthy email provider becomes the first choice.

### 6.5 How health is tracked

Every send result updates a small health score in Redis: did it work, and how long did it take, over the last few minutes. When a provider fails too often, we use a **circuit breaker**. It works like a fuse in your house:

- **Closed (normal):** traffic flows.
- **Open (tripped):** the provider fails too often, so we stop sending to it for a short time, for example one minute.
- **Half-open (testing):** after the pause, we send a tiny bit of traffic. If it works, we go back to normal. If not, we pause again.

### 6.6 Where the rules live

In a small settings table (or config file): which providers exist, what each one supports, and how much speed, cost, and quality count at each priority. We can change these without changing the code. Health scores are not settings. They come from live results.

### 6.7 Trade-offs

- **Rules need tuning.** The first scores will be guesses. We watch real delivery results and adjust. That is normal.
- **Health data is a little late.** The Router might pick a provider that just started failing. That is fine, because retries and the backup list cover it.
- **Do not jump around.** If a provider keeps flipping between healthy and unhealthy, traffic would bounce back and forth. The circuit breaker’s pause and slow return prevent that.
- **Keep it simple first.** Start with one provider per channel and basic scores. Add more when the first ones show their limits. A fancier Router can wait.

**Decision for now:** a rule-based Router with filters, scores, health tracking, and a backup list. Nothing more.

---

## 7. Data (what we store, at a high level)

This is the data model at a high level: the main things we store, how they connect, and a few rules. Exact column types come later, in the LLD.

### 7.1 The main things we store

| Thing | What it is | Main fields |
| --- | --- | --- |
| **Tenant** | A client account. A company or one person, no difference. | name, plan, status |
| **Plan** | The limits for a type of account. | rate per minute, monthly quota, high-priority share, allowed channels, max active keys |
| **User** | A person who logs into the dashboard. Not used until the dashboard exists. | tenant, email, role |
| **API key** | A secret a client’s server uses to call us. | tenant, key hash, first few characters, status (active or revoked), last used |
| **Sender identity** | The “From” we send as: an email domain, an SMS sender name, or a number. | tenant, channel, value (like `you.com`), provider where it is verified, status (pending, verified, failed), DNS records to add |
| **Template** | A named message with blanks. | tenant, name, channel, sensitive flag, which version is live |
| **Template version** | One frozen copy of a template. | template, version number, subject, text body, HTML body, variables, status (draft, published, archived), SMS registration ID where needed |
| **Notification** | One send request. | our notification ID, tenant, client idempotency key, channel, recipient (encrypted, plus a hash and a masked copy), priority, template version (optional), rendered content (encrypted), sensitive flag, sender identity, status, attempts, deferrals, `stuck_after`, give-up time, created and updated times |
| **Attempt** | One try at sending. A notification can have several. | notification, attempt number, provider, provider message ID, status (SENDING, SENT, DELIVERED, FAILED, ABANDONED), error and reason, times |
| **Outbox row** | A to-do note: “publish this job”. Saved in the same transaction as the notification. | notification, priority, status (new, published, failed), publish attempts, next attempt time, created and published times |
| **Inbox row** | One provider event we received, saved before we reply `2xx`. | source, event ID (unique), raw payload, processed (yes or no), received time |
| **Idempotency key** | The client’s key, kept for 24 hours. Its own table, not partitioned (see 7.3). | tenant, key (unique with tenant), notification ID, request hash, expires at |
| **Suppression** | A recipient we must not send to (hard bounce, complaint, unsubscribe). We store a hash only. | tenant, channel, recipient hash, reason |
| **Provider** | A company that really delivers messages. These are ours, shared by all tenants. Credentials are in environment variables, not here. | name, channel, countries, supports lookup, cost, speed and quality scores |
| **Routing rule** | How much speed, cost, and quality count for each channel and priority. | channel, priority, weights |
| **Webhook endpoint** | Where a client wants delivery news sent. | tenant, URL, events wanted, signing secret (encrypted), status |
| **Webhook delivery** | One try at telling the client about an event. | endpoint, notification, event ID, status, retry count, next retry time |
| **Usage counter** | How many notifications each tenant had accepted. Rebuilt from the notifications table. | tenant, month, channel, count |

### 7.2 How they connect

```
Tenant
 |-- has many --> User
 |-- has many --> ApiKey
 |-- has many --> SenderIdentity ---- verified at ----> Provider
 |-- has many --> Template ---- has many ----> TemplateVersion
 |-- has many --> WebhookEndpoint ---- has many ----> WebhookDelivery
 |-- has many --> UsageCounter
 '-- has many --> Notification
                    |-- may use ------> TemplateVersion
                    |-- sends from ---> SenderIdentity
                    |-- has one ------> OutboxRow
                    '-- has many ----> Attempt ---- made through ----> Provider

Provider ---- ranked using ----> RoutingRule
```

### 7.3 Rules for the data

- **Identifiers.** A notification has three IDs. The **client idempotency key** comes from the client and is unique per tenant. Our **notification ID** is a ULID created by us. It is globally unique and is used everywhere after that: queue messages, provider tags, logs, and callbacks. The **provider message ID** comes from the provider, and we store it on the attempt. A notification’s created time is the time inside its ULID, so an ID alone tells us which monthly partition to look in.
- **Enums are stored as stable text codes,** like `HIGH`, `NORMAL`, `LOW`, `QUEUED`. Never store the position number, because reordering an enum in code would change old rows.
- **Status rules.** Inside one attempt, status moves forward: SENDING, then SENT, then DELIVERED or FAILED. A notification can go back to QUEUED only for a retry or a deferral (see 5.13 and the LLD). DELIVERED and FAILED are final.
- **Provider evidence wins.** A callback that proves the provider has the message moves the notification to SENT or DELIVERED, even while a retry is queued. The retry is then skipped.
- **Callbacks are matched** to an attempt by the tag we put on the send (notification ID and attempt number), with the provider message ID as a backup. Inbox rows are unique by event ID, so a repeated event changes nothing.
- **Idempotency keys** live in their own table. The notifications table is split by month, and Postgres needs the partition key in any unique constraint, so `(tenant, key)` cannot live on the partitioned table. Keys expire after 24 hours.
- **Published template versions never change.** A template has a pointer to its live version. A notification points at the exact version it used. Rolling back moves the pointer.
- **A notification keeps its rendered content** (encrypted) so a retry sends exactly the same message. Sensitive messages keep it only until a final status (see 7.4).
- **Disable, do not delete,** keys, templates, and senders. Old notifications must still make sense.
- **One email domain belongs to one tenant.**
- **Every table for a client carries `tenant_id`,** and every query filters by it. Postgres Row Level Security is a second safety net.
- **Webhook secrets are encrypted.** Provider credentials are not in the database at all.

### 7.4 How long we keep things

These numbers are a starting point, and we can change them.

- **Full content** (the rendered message): 30 days. Plans can extend this up to 90 days.
- **Metadata only** (status, times, channel, template version, provider, a masked recipient): about 1 year, for billing, support, and disputes.
- **Sensitive messages,** such as OTPs: the content is kept encrypted only until the message reaches a final status (delivered, failed, or cancelled), then it is wiped in the same step. We need it until then, because a retry must send the same message. A masked copy like “Your OTP is \*\*\*\*\*\*” stays. The client can mark a message, or a whole template, as sensitive.
- **Delete on request.** A client can ask us to erase a person’s data, to follow privacy laws.
- **Cleanup jobs** run on every pod and are safe to run twice. They remove published outbox rows older than about a day, expired idempotency keys, processed inbox rows, and old webhook deliveries.

**The golden rule:** every table that belongs to a client carries a `tenant_id`, and every query filters by it. This is how we make sure Client A can never see Client B’s data.

---

## 8. Auth, limits and quotas

### How API key auth works (short version)

Think of a hotel key card. The card holds a random code. The hotel system looks it up and says “this opens room 412”.

- We create a random secret and show it once.
- We store only its SHA-256 hash.
- The client sends the key in the `Authorization` header over HTTPS.
- We hash what they send, look it up, and learn which tenant it is.

### Three layers of protection

1. **Rate limit:** how fast. Counted in Redis per tenant (and per key). Over the limit gets `429`.
2. **Quota:** how much in total. Counted per month per tenant.
3. **Plan limits:** what they may do at all (this is authorization), for example SMS only for paid plans, or a cap on high-priority sends.

### How rate limiting works

We use a **token bucket**. Picture a bucket of tokens for each client:

- Every request takes one token.
- The bucket refills at a steady speed.
- If the bucket is empty, the request gets `429` and a `Retry-After` header that says when to try again.

This lets a client send a short burst (a full bucket) while the average speed still stays under the limit.

The buckets live in **Redis**. One small atomic script checks and updates a bucket in a single step. All pods use the same Redis, so all pods share the same count (see 9.3).

The monthly quota works in a similar way: a counter in Redis that is saved to Postgres regularly. Postgres is the record we trust for usage and billing.

We send the headers `X-RateLimit-Limit` and `X-RateLimit-Remaining` on every reply, so clients can slow down on their own.

### Starting defaults

These numbers are a starting point, and we can change them per plan.

- 100 requests per minute per tenant.
- 1,000 notifications per month.
- Up to 20% of the plan’s monthly quota can be high priority (for example, 200 of 1,000). Past that, extra messages are still sent, but as normal priority.
- Up to 3 active API keys per tenant.

### Why limits matter more for us than for most services

Because **we** use our own provider accounts, one bad client can get **our** SendGrid or Twilio account banned. So limits are a safety feature, not a nice-to-have.

---

## 9. Designing for many pods

You said we will run many pods later. The goal is simple: going from 2 pods to 20 should mean changing a number, not rewriting code. We design for that now, and we only run 2 pods until we need more.

### 9.1 Where does load balancing happen?

**At the very front, before everything else.** The load balancer has to pick a pod before any pod can check anything. This is the order for one request:

1. The client calls our public address. The **load balancer** receives it.
2. It sends the request to one **healthy API pod**.
3. That pod checks **authentication**: who are you? (the API key)
4. Then **authorization**: what may you do? (your plan, your allowed channels)
5. Then **rate limit and quota**: are you sending too much?
6. Then it validates the request, saves it, queues it, and replies `202`.

Any pod can get any request, so **every pod must be able to do all the checks alone**. That is why the checks use shared storage (Redis and Postgres) and never the memory of one pod.

**Different parts spread their work in different ways:**

| Part | How the work is spread |
| --- | --- |
| API pods | The load balancer picks a pod for each request. |
| Webhook receiver | Runs inside the API pods, so it uses the same load balancer. |
| Dashboard | Same: it sits behind the same load balancer. |
| Worker pods | No load balancer. Each worker pulls the next job from the queue, and the queue gives each job to only one worker. |

### 9.2 The golden rule: a pod holds no memory of its own

Think of a pod as disposable. It can be killed or replaced at any moment. So anything important lives **outside** the pod:

- **Postgres:** the permanent facts (tenants, keys, notifications, status).
- **Redis:** fast shared facts (rate limit counters, key cache, provider health).
- **The queue:** jobs that are waiting.

If a pod dies, nothing is lost. Another pod just carries on.

### 9.3 What goes wrong with many pods (and the fix)

| Problem | What goes wrong | The fix |
| --- | --- | --- |
| Rate limit counted inside each pod | A limit of 100 a minute with 5 pods becomes 500 a minute. | Count in Redis. All pods share one counter. |
| Two workers take the same job | The same message is sent twice. | A conditional update: QUEUED to CLAIMED, only if the row is still QUEUED. Zero rows changed means someone else has it, so skip. |
| Two janitors act on the same row | A row is re-queued twice. | Conditional updates. Each change checks the row is still in the state the janitor saw. |
| Two outbox publishers pick the same rows | A job is published twice. | `FOR UPDATE SKIP LOCKED`, so each pod takes different rows. |
| More workers than the provider allows | The provider rejects us. More workers do not add provider capacity. | One shared provider limit in Redis that all workers obey. |
| Too many database connections | 20 pods with 10 connections each is 200. | A small connection pool per pod. Add a connection pooler later. |
| A pod dies in the middle of a job | The job could be stuck. | The lease runs out, and the janitor re-queues it. Nothing stays stuck forever. |
| A revoked key still works on some pods | A pod kept its own copy of the key. | Keep the key cache in Redis only, with a short time to live. Revoke once, and every pod sees it. |
| Provider callbacks reach different pods, or arrive out of order | “Delivered” arrives before “sent”, and the status goes backwards. | Inbox table with unique event IDs. Status only moves forward inside an attempt. |
| Deploying a new version | Old and new pods run side by side for a while. | Database changes and queue messages must work with both versions. Add first, remove later. |

### 9.4 How we grow

- **API pods:** add more when requests per second or CPU go up.
- **Worker pods:** add more when the queue gets longer.
- **Health checks:** each pod answers “am I ready for traffic?”, so the load balancer skips it when it is not. When a pod is told to stop, it finishes its current job first.
- **The shared parts are the next limit.** Postgres, Redis, and the queue do not grow just by adding pods. They need their own plans (a bigger machine, replicas, clustering). We do not need that yet, but we should know it is coming.

### 9.5 The trade-off, and a decision

Designing for many pods from day one costs a bit of extra work now: shared counters, locks, no local memory. But fixing a “works on one pod only” design later is much more painful. So we build it right and run only two pods at first.

**Decision:** if Redis goes down, rate limiting does not stop the service. Each pod switches to a small limit of its own until Redis is back. We accept a little risk for a short time, because stopping every client would be worse. An alert tells us right away.

---

### 9.6 Targets we design for

These are assumed numbers, to check the design against. We can change them later.

|  | MVP launch | Design target (grow by adding pods) |
| --- | --- | --- |
| Tenants | 100 | 10,000 |
| Sustained rate | 50 per second (about 4 million a day) | 500 per second (about 43 million a day) |
| Burst | 500 per second for 5 minutes | 2,000 per second for 5 minutes |
| Accept a request (p99) | Under 200 ms | Under 200 ms |
| High priority, accepted to handed to provider (p99) | Under 5 seconds | Under 5 seconds |
| Normal and low priority | Under 1 minute, and under 15 minutes | Same |
| API availability | 99.9% | 99.95% |
| Accepted notification lost | Never | Never |
| Recovery after a failure | 30 minutes | 5 minutes (automatic failover) |

**Worker sizing example:** 500 sends a second, at about 0.5 seconds each, means about 250 sends in flight. That could be 25 worker pods, each running 10 sends at once.

**When we change something:**

- **Outbox polling:** move to CDC when the publish delay stays above about 1 second, or at 500 or more per second sustained.
- **Postgres:** start with one primary and a standby, with notifications split by month. Past about 500 per second, batch the status updates and move the outbox and attempts to their own database. Past about 2,000 per second, split by tenant.
- **RabbitMQ:** a 3-node cluster. Look at Kafka only if we need replay, or backlogs of millions of messages.
- **Providers:** they and the carriers will limit our send rate before our own system does. So the first scaling step is more providers and sender numbers.

---

## 10. Tech choices and trade-offs

You already know Java, Spring Boot, Redis, and PostgreSQL, so we lean on those.

| Decision | Recommended | Why | The catch |
| --- | --- | --- | --- |
| Language and framework | Java + Spring Boot | You know it well, and it has solid support for security and queues. | Heavier than some alternatives, but fine here. |
| Main database | PostgreSQL | Strong consistency and good for tenant data and status tracking. | Needs care as the notifications table grows (plan for cleanup or partitioning later). |
| Cache and counters | Redis | Very fast, great for rate limits and health scores. | It is not the source of truth. Never keep the only copy of anything important here. |
| Queue | RabbitMQ | Built-in priority queues, retries, and dead-letter queues. Simple to run. | One more thing to run and monitor. |
| Queue (alternatives) | Kafka (later), or Redis Streams | Kafka is great for replay, very high volume, and event streams (billing, analytics). Redis Streams means fewer moving parts. | Kafka has no built-in priority or retry delays, so we would build priority topics and retry topics ourselves. Redis Streams needs more reliability work too. Neither is needed for the MVP. |
| API style | REST + JSON | Everyone knows it. | Less strict than gRPC, but much easier for clients. |
| Start as | One app (modular monolith), built once and run in two modes: API pods and worker pods | Simple to build and deploy. | Must keep the code tidy so it can be split later. |
| Hosting | Docker Compose first (two API copies and two workers behind Nginx), Kubernetes in production, with managed Postgres, Redis, and RabbitMQ (LLD section 36.7) | Easy to run on your laptop, and it tests the many-pods design early. | You manage uptime yourself, and Kubernetes has its own learning curve. |
| Email provider (first) | SendGrid | Simple API, an API to set up client domains, and delivery event webhooks. | Check current pricing and trial limits first. Amazon SES is a common alternative we can add later behind the same adapter. |
| SMS provider (first) | Twilio | Worldwide coverage, delivery status callbacks, and good guides for sender registration. | Prices and rules differ a lot by country. A local provider can be added later for cheaper routes. |
| Rate limiting | Token bucket in Redis | Allows short bursts, is easy to explain, and gives one count shared by all pods. | Needs a fallback when Redis is down (see 9.5). |

### Four honest trade-offs worth thinking about

**1. Speed vs safety on the API reply.** We reply `202` *before* sending. That is fast, but the client does not know yet if it worked. The fix is the status and webhooks. This is the normal way to do it.

**2. “At least once” vs “exactly once”.** Exactly-once delivery is almost impossible in distributed systems. We aim for **at least once, plus idempotency** so duplicates are rare. A very small chance of a duplicate is better than a lost OTP.

**3. Resell vs bring your own provider keys.** We chose to use **our** provider accounts. This makes it very easy for clients (zero setup), but we take on cost, abuse risk, and deliverability. If this gets heavy, we can later add “bring your own keys” as an option.

**4. RabbitMQ now, Kafka maybe later.** RabbitMQ has priority queues, retries, and dead-letter queues built in, so the MVP stays simple. Kafka is better at replay and very high volume, but we would have to build priority topics and retry topics ourselves. We keep the queue behind a small interface in our code, so switching later is a small change.

---

## 11. Edge cases (the things that go wrong)

### Duplicates and lost messages

- **Client retries the same request after a timeout.** The idempotency key catches it. We return the first result.
- **We saved the notification but crashed before queuing it.** The outbox covers this. The job request was saved in the same transaction, so the publisher still puts it on the queue (see 5.10).
- **The same job reaches two workers.** The first one claims it. The second finds it already taken and skips it.
- **A worker crashes halfway through sending.** The queue gives the job to another worker. The provider call might happen twice, so we pass our notification ID to the provider where they support it.
- **Provider accepted the message, but we never got the answer (timeout).** We cannot be sure whether it was sent. This is the unknown case. The wait and retry rules in 5.13 and 5.17 handle it. A rare duplicate is accepted.

The full list of duplicate places is in 5.11.

### Provider problems

- **A provider is down.** The health score drops, the Router skips it, and the backup is used.
- **A provider is slow but not down.** Use timeouts. Treat very slow as failed.
- **All providers for a channel are down.** Keep jobs in the queue and retry for a while. Tell the client through status that it is delayed.
- **A provider changes its API.** The adapter layer limits the damage to one file.
- **Our provider account gets rate limited or suspended.** Alert us right away and route around it.

### Client problems

- **Client’s webhook server is down or slow.** We retry for 24 hours with the same event ID, then stop. The client can still fetch the status through the API.
- **Client sends a huge burst.** Rate limit them. Later, add a per-tenant concurrency cap in the workers, so one big backlog does not delay everyone else (the noisy neighbor problem).
- **Client sends a bad phone number or email.** Shape checks in the API return `400`. Deeper checks in the worker mark the notification FAILED with a reason.
- **Client sends spam or abusive content.** Quotas, content rules, and an instant kill switch per tenant.
- **Client wants to cancel a notification.** Possible only while it is QUEUED. A cancel endpoint does a conditional update. Once it is SENDING, it is too late.

### Templates and senders

- **A client edits a template while messages are queued.** The version is fixed when we accept the request, so queued messages keep the version they started with.
- **A variable is missing** (the template needs `{{otp}}` and the request has none). Reject with `400` and name the missing variable. Nothing is queued.
- **The client names a sender that is not verified.** Reject with a clear error. If they name none, we use their default verified sender, or our shared sender.
- **A client removes their DNS records later.** Mail starts failing or landing in spam. We re-check verified domains regularly, mark the sender `FAILED`, and tell the client.
- **Someone tries to verify a domain that is not theirs.** They cannot add the DNS records, so the check never passes. Also, one domain can belong to only one tenant.
- **SMS sender approval takes weeks.** Until it is approved, we use the shared sender, and the client puts their brand in the text.
- **An SMS template version is not registered yet** (in countries that require it). It cannot be used until it is approved.
- **A client wants to go back to an old template version.** Publish it again as the live version. Old versions are archived, never deleted.

### Message rules in the real world

- **Transactional vs marketing.** OTPs and receipts are different from promotions. Many countries have extra rules for marketing messages, like needing consent and an unsubscribe link. Ask clients to label the type.
- **SMS regulations.** Some countries require sender IDs or message templates to be registered before SMS can be sent (India and the US both have this). This affects which providers and routes we can use.
- **Email reputation.** Bad senders hurt everyone sharing the same sending domain. We need SPF and DKIM set up, and bounce and complaint handling.
- **Do-not-contact list.** Once a person unsubscribes or an address bounces hard, we should stop sending to it.

### Router problems

- **The Router picks a provider that just started failing.** Health data is a few seconds late. The worker retries, then moves to the next provider on the backup list.
- **A provider keeps flipping between healthy and unhealthy.** Traffic would bounce back and forth. The circuit breaker waits before trying the provider again, and sends only a little traffic at first.
- **No provider can handle the request** (for example, a country nobody supports). Mark it `FAILED` with the reason “no provider available”. Do not retry.
- **All good providers are close to their own limits.** Use the next best provider, or let the job wait in the queue for a little while.
- **A bad rule change sends all traffic to one provider.** Keep the rules in version history, change them in small steps, watch the dashboards after each change, and be able to roll back fast.

### Data and time

- **Time zones.** Store all times in UTC.
- **Huge notifications table.** Delete or archive old rows using the retention rules in section 7.
- **Personal data.** Phone numbers and emails are private. Keep message bodies only as long as needed and never log them in plain text.

---

## 12. Security checklist

- HTTPS everywhere.
- API keys: random, long, hashed, never logged.
- Provider credentials live in environment variables or a secret manager, never in the database or in git. Webhook signing secrets are encrypted at rest.
- `tenant_id` on every query, plus Postgres Row Level Security as a safety net.
- Verify the signature on every incoming provider callback. Reject it if the signature is wrong.
- Sign our outgoing webhooks, so clients can check they really came from us.
- Client webhook URLs can be abused to reach our internal network (SSRF). Allow only HTTPS, block private and internal addresses (including cloud metadata addresses), do not follow redirects, and use strict timeouts. Check the resolved address before calling.
- Templates use a logic-less engine (Mustache style) with escaped variables. Client-written templates must never run code.
- Rate limit the sign-up and login pages too.
- Never put secrets in code or in git.

---

## 13. How we observe the system

If you cannot see it, you cannot fix it. Even for a personal project, track:

- **Queue length** (is work piling up?)
- **Send success rate per provider** (is one getting worse?)
- **Time from request to delivered**
- **Number of 401 and 429 errors per tenant**
- **Dead-letter queue size** (should be near zero)
- **Age of the oldest unpublished outbox row** (should stay at a few seconds; alert over 30 seconds)

Alerts only for things that need a human: dead-letter queue growing, a provider’s success rate falling off a cliff, or the queue not draining.

---

## 14. Build phases

Build small, make it work, then grow. Do not build everything at once.

**The MVP line:** Phases 0 to 5, plus a minimal dashboard (Phase 8), are the MVP. At the end of them, a client can send email and SMS with an API key, with priorities, limits, retries, and delivery updates, using our shared sender. Templates and own sender names come right after. This is our suggestion, and you can move the line.

**Phase 0: Setup** Project skeleton. Docker Compose with Postgres, Redis, RabbitMQ, and Nginx as a simple load balancer in front of two API copies. *Done when:* everything starts with one command, and a request can land on either API copy.

**Phase 1: Walking skeleton** One test tenant, created through the admin API (see the LLD). `POST /v1/notifications` for email only. API saves the notification and an outbox row, a publisher queues it, a worker sends with SendGrid, status updates. *Done when:* you can send a real email through the whole path.

**Phase 2: Multi-tenant and API keys** Tenants and plans tables, the admin API to create tenants and keys, key generation and hashing, auth filter, `tenant_id` everywhere. Rate limits and quotas in Redis, shared by all API pods. *Done when:* two test tenants cannot see each other’s data, and limits work.

**Phase 3: Reliability** The notification states (5.13), the worker steps (5.14), the claim and lease, the attempt counter and limits (5.17), the janitor (5.16), the inbox for callbacks, the dead-letter queue, and the three priority queues. *Done when:* you can kill a worker at each step (after claim, before the call, after the call), and nothing is lost or sent twice beyond the known rare case.

**Phase 4: SMS and the Router** Add the SMS adapter (push comes later). Build the rule-based Router with health scores and a backup list. Each channel starts with one real provider, so test the fallback with a fake second provider. *Done when:* the fake second provider takes over when you turn the first one off.

**Phase 5: Status and webhooks** Provider webhooks in, client webhooks out, status API (`GET /v1/notifications/{id}`). *Done when:* a client gets a “delivered” callback.

**Phase 6: Versioned templates** Template and template version tables, the publish flow, sending with `template` and `variables`, and the version saved on every notification. *Done when:* you can publish v1, then v2, and see exactly which version each message used.

**Phase 7: Sender identity** Email domain verification (DNS records) and SMS sender registration. The Router only picks providers where the sender is verified. *Done when:* a test domain gets verified and an email goes out from it.

**Phase 8: Dashboard** Minimal dashboard: sign in, send a test message, see messages and their status, manage API keys, templates, webhooks, senders, and suppressions. See the LLD, section 34. *Done when:* a new client can sign up, create an API key, and send without you touching anything.

**Phase 9: Polish** Templates, metrics and alerts, data cleanup, docs for clients.

**Later:** push notifications, team members per account, billing, bring your own provider keys, scheduling, A/B routing, multi-region.

---

## 15. Decisions so far, and open questions

Here is what we decided, and what is still open.

**Decided:**

1. **Channels at launch:** email and SMS.
2. **Providers:** SendGrid for email and Twilio for SMS, one each to start. The design allows more (see section 10).
3. **Sending is async** from day one.
4. **Priorities:** yes. Three levels (high, normal, low), with one RabbitMQ queue each. High priority is capped at 20% of a plan’s monthly quota, and extra messages are sent as normal (see section 8).
5. **Retention:** standard practice (see 7.4).
6. **Sandbox mode:** not now.
7. **First users:** a company or an individual, no difference. This is a full app, and the MVP comes first (see section 14).
8. **Queue:** RabbitMQ.
9. **Templates** are versioned.
10. **Sender identity:** clients can send as themselves after they verify. We use a shared sender until then.
11. **MVP line:** Phases 0 to 5 and the minimal dashboard (Phase 8).
12. **Validation:** quick shape checks in the API, deep checks in workers. A deep failure is marked FAILED with a clear reason.
13. **Rate limiting:** a token bucket in Redis, shared by all pods (see section 8).
14. **If Redis goes down:** each pod uses a small limit of its own until Redis is back (see 9.5).
15. **Saving and queuing:** every priority uses the outbox pattern (see 5.10). High priority is only polled faster.
16. **Duplicates and retries:** handled at every step, as described in 5.11, 5.12, 5.13 and 5.18.
17. **Retries happen in one place:** every retry goes through the queue and the janitor, with one counter per notification (see 5.17).
18. **Cleanup:** the janitor runs on every pod, using conditional updates (see 5.16).
19. **Idempotency keys:** a separate table, not partitioned (see 7.3).
20. **Our own notification ID** is used everywhere after the client key is checked (see 7.3).
21. **Bootstrap:** tenants and API keys are created through an internal admin API at first (see the LLD).
22. **Sensitive messages:** the content is kept encrypted only until the message reaches a final status, then wiped. Only a masked copy stays.
23. **Suppression list:** we store hashes only. Hard bounces, spam complaints, and unsubscribes are added automatically.
24. **Lost jobs:** every non-final status has a `stuck_after` time, and the janitor handles all of them (see 5.16).
25. **Worker capacity:** dedicated worker threads per priority, so one queue cannot block another.
26. **Provider evidence wins:** a callback proving the provider has the message cancels a queued retry (see 5.13).
27. **Which document wins:** if the HLD and the LLD disagree, the LLD wins.

**Still open (nothing here blocks the MVP):**

1. **Plans and pricing:** the names of the plans and their exact limits.
2. **Where to host first:** one server with Docker Compose, or managed Kubernetes.
3. **Push notifications:** which provider to use, and how clients share their app credentials (later).
4. **Provider costs:** check the current plans and trial limits of SendGrid and Twilio before signing up. Checked facts: SendGrid can look up a message by its status API only with a paid add-on, so we do not depend on it. Twilio can look up a message by its ID, which we store from the send response. Both are in the LLD, section 29.

---

## 16. Testing the hard cases

These tests prove the design works. Each one has an expected result.

| Test | Expected result |
| --- | --- |
| Kill a worker right after CLAIMED | The lease runs out after 60 seconds, the job is re-queued, and it is sent once. |
| Kill a worker after SENDING, before the call | The janitor retries after the wait for that priority. Sent once. |
| Provider accepts, but the worker dies before saving SENT | The callback (if it arrives) moves the attempt forward. If it does not arrive in time, one retry happens. A rare duplicate is accepted. |
| RabbitMQ confirm is lost, so the publisher publishes twice | Two jobs in the queue. The second claim fails, and it is skipped. Sent once. |
| Two janitors run on the same expired row | Only one of them changes it. The other changes 0 rows. |
| The same callback arrives twice, or out of order | One final status. The inbox ignores the repeat. |
| The client retries after a timeout with the same key | The same notification ID comes back. Nothing new is queued. |
| Same key, different body | `409`. |
| Redis is down during a burst | Each pod uses its own small limit, and the alert fires. |
| Postgres is down during a request | `503`. No half-saved rows, because each step is one transaction. |
| A client webhook URL points at a private address | Rejected at registration and at call time. |
| A template is missing a variable | `400`, and nothing is queued. |

## 17. What to improve next

Suggested order for our next rounds:

1. Read the whole doc once and mark anything that is still hard to follow.
2. Zoom into the **Router** and the **scoring rules** in more detail, since they are the most unique part.
3. Review the LLD schema and state-change SQL first.
4. Hand the HLD and the LLD to an implementer, and build in the order given in the LLD.
