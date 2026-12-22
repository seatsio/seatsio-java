# seatsio-java, the official seats.io Java SDK

[![Maven Central](https://img.shields.io/maven-central/v/io.seats/seatsio-java)](https://central.sonatype.dev/namespace/io.seats)
[![Build Status](https://img.shields.io/github/actions/workflow/status/seatsio/seatsio-java/build.yml)](https://github.com/seatsio/seatsio-java/actions/workflows/build.yml)

## Installing seatsio-java

seatsio-java is available in the Maven Central repository:

```
// build.gradle
dependencies {
  compile 'io.seats:seatsio-java:91.11.0'
}

// pom.xml
<dependency>
  <groupId>io.seats</groupId>
  <artifactId>seatsio-java</artifactId>
  <version>91.11.0</version>
</dependency>
```

Note that v74.0.0 is the first version that's hosted on Maven Central instead of on JitPack.

## Java version

You need at least Java 17 to use seatsio-java.

## Versioning

seatsio-java follows semver since v52.2.0.

## Usage

### General instructions

To use this library, you'll need to create a `SeatsioClient`:

```java
import seatsio.SeatsioClient;
import seatsio.Region;

SeatsioClient client = new SeatsioClient(Region.EU, <WORKSPACE SECRET KEY>);
...
```

You can find your _workspace secret key_ in the [settings section of the workspace](https://app.seats.io/workspace-settings).

The region should correspond to the region of your account:

- `Region.EU`: Europe
- `Region.NA`: North-America
- `Region.SA`: South-America
- `Region.OC`: Oceania

If you're unsure about your region, have a look at your [company settings page](https://app.seats.io/company-settings).

### Creating a chart and an event

```java
import seatsio.SeatsioClient;
import seatsio.Region;
import seatsio.charts.Chart;
import seatsio.events.Event;

SeatsioClient client = new SeatsioClient(Region.EU, <WORKSPACE SECRET KEY>);
Chart chart = client.charts.create();
Event event = client.events.create(chart.key());
System.out.println("Created event with key " + event.key());
```

### Booking objects

```java
import seatsio.SeatsioClient;
import seatsio.Region;
import seatsio.events.Event;

SeatsioClient client = new SeatsioClient(Region.EU, <WORKSPACE SECRET KEY>);
client.events.book(<AN EVENT KEY>, Arrays.asList("A-1", "A-2"));
```

### Releasing objects

```java
import seatsio.SeatsioClient;
import seatsio.Region;

SeatsioClient client = new SeatsioClient(Region.EU, <WORKSPACE SECRET KEY>);
client.events.release(<AN EVENT KEY>, Arrays.asList("A-1", "A-2"));
```

### Booking objects that have been held

```java
import seatsio.SeatsioClient;
import seatsio.Region;

SeatsioClient client = new SeatsioClient(Region.EU, <WORKSPACE SECRET KEY>);
client.events.book(<AN EVENT KEY>, Arrays.asList("A-1", "A-2"), <A HOLD TOKEN>);
```

### Changing object status

```java
import seatsio.SeatsioClient;
import seatsio.Region;

SeatsioClient client = new SeatsioClient(Region.EU, <WORKSPACE SECRET KEY>);
client.events.changeObjectStatus(<AN EVENT KEY>, Arrays.asList("A-1", "A-2"), "unavailable");
```

### Listing all charts

```java
import seatsio.SeatsioClient;
import seatsio.Region;
import seatsio.charts.Chart;

SeatsioClient client = new SeatsioClient(Region.EU, "<WORKSPACE SECRET KEY>");

Stream<Chart> charts = client.charts.listAll();
charts.forEach(chart -> {
  System.out.println("Chart " + chart.key());
});
```

Note: `listAll()` returns a stream, which under the hood calls the seats.io API to fetch charts page by page. So multiple API calls may be done underneath to fetch all charts.

### Retrieving object category and status (and other information)

```java
import seatsio.SeatsioClient;
import seatsio.Region;
import seatsio.events.EventObjectInfo;

SeatsioClient client = new SeatsioClient(Region.EU, "<WORKSPACE SECRET KEY>");

Map<String, EventObjectInfo> eventObjectInfos = client.events.retrieveObjectInfos(event.key(), List.of("A-1", "A-2"));

System.out.println(eventObjectInfos.get("A-1").categoryLabel());
System.out.println(eventObjectInfos.get("A-1").categoryKey());
System.out.println(eventObjectInfos.get("A-1").status());

System.out.println(eventObjectInfos.get("A-2").categoryLabel());
System.out.println(eventObjectInfos.get("A-2").categoryKey());
System.out.println(eventObjectInfos.get("A-2").status());
```

### Listing charts page by page

E.g. to show charts in a paginated list on a dashboard.

Each page contains an `items` array of charts, and `nextPageStartsAfter` and `previousPageEndsBefore` properties. Those properties are the chart IDs after which the next page starts or the previous page ends.

```java
// ... user initially opens the screen ...

Page<Chart> firstPage = client.charts.listFirstPage();
for(Chart chart: charts.items) {
  System.out.println("Chart " + chart.key())
}
```

```java
// ... user clicks on 'next page' button ...

Page<Chart> nextPage = client.charts.listPageAfter(firstPage.nextPageStartsAfter);
for(Chart chart: charts.items) {
  System.out.println("Chart " + chart.key())
}
```

```java
// ... user clicks on 'previous page' button ...

Page<Chart> previousPage = client.charts.listPageBefore(nextPage.previousPageEndsBefore);
for(Chart chart: charts.items) {
  System.out.println("Chart " + chart.key())
}
```

### Creating a workspace

```java
import seatsio.SeatsioClient;
import seatsio.Region;

SeatsioClient client = new SeatsioClient(Region.EU, <COMPANY ADMIN KEY>); // company admin key can be found on https://app.seats.io/company-settings
client.workspaces.create("a workspace");
```

### Creating a chart and an event with the company admin key

```java
import seatsio.SeatsioClient;
import seatsio.Region;
import seatsio.charts.Chart;
import seatsio.events.Event;

// company admin key can be found on https://app.seats.io/company-settings
// workspace public key can be found on https://app.seats.io/workspace-settings
SeatsioClient client = new SeatsioClient(Region.EU, <COMPANY ADMIN KEY>, <WORKSPACE PUBLIC KEY>);
Chart chart = client.charts.create();
Event event = client.events.create(chart.key());
System.out.println("Created event with key " + event.key());
```

### Listing categories

```java
import seatsio.SeatsioClient;
import seatsio.Category;

SeatsioClient client = new SeatsioClient(Region.EU, "<WORKSPACE SECRET KEY>");

List<Category> categories = client.charts.listCategories("the chart key");
categories.forEach(category -> {
  System.out.println("Category " + category.label());
});
```

### Updating a category
```java
import seatsio.charts.CategoryKey;
import seatsio.charts.CategoryUpdateParams;
import seatsio.SeatsioClient;

SeatsioClient client = new SeatsioClient(Region.EU, "<WORKSPACE SECRET KEY>");

client.charts.updateCategory("the chart key", CategoryKey.of("the category key"),
  new CategoryUpdateParams("New label", "#cccccc", false));
```

## Error handling

When an API call results in a 4xx or 5xx error (e.g. when a chart could not be found), a SeatsioException is thrown.

This exception contains a message string describing what went wrong, and also these properties:

- `errors`: a list of errors that the server returned. In most cases, this array will contain only one element, an instance of ApiError, containing an error code and a message.
- `requestId`: the identifier of the request you made. Please mention this to us when you have questions, as it will make debugging easier.
- `idempotencyKey`: the `Idempotency-Key` (a `UUID`) sent with a write (see [Idempotency](#idempotency)), or `null` for other requests.
- `outcomeIsUnknown()`: `true` when a write may or may not have been executed. See [Unknown outcome](#unknown-outcome).

If the server returns an error response without an error code (for example, an empty `errors` array), `errors` is what the server sent (an empty list, or `null` when the response has none), `requestId` is still set if the response contains one, and the message contains the HTTP status and the response body. If the response body is not a JSON object, `errors` and `requestId` are `null`.

## Idempotency

Every write (any request other than `GET`, `HEAD`, `OPTIONS` or `TRACE`; in this SDK, every `POST` and `DELETE`) is sent with an `Idempotency-Key` header, a v4 UUID generated by the client. When idempotency is turned on for your company, the server executes a request with a given key at most once, and replays the original response when it receives the same request with the same key again. The server keeps a key for 10 minutes. When idempotency is off, the server ignores the key and says so in the `Idempotency-Key-Status: ignored` response header. Idempotency can be turned on or off at any time, so the client never assumes that the server honours the key.

## Automatic retries

The client retries a request automatically, with the same idempotency key, when:

- the request didn't reach the server (for example, the connection was refused, or the connect timed out);
- the server was rate limiting (`429 - Too Many Requests`);
- an earlier request with the same key was still being executed (`409` with error code `IDEMPOTENCY_KEY_IN_USE`);
- the server had an internal error (`5xx`): a `GET` always, a write only when the response has `Idempotency-Key-Status: executed`, which means the server ran the write under its key and will replay or run it once on a retry;
- the response to a `GET` was lost (for example, a connection reset). A `GET` that hits the 10-second read timeout is not retried: a query that took too long once will most likely take too long again.

A write is not retried after a lost response (for example, a read timeout or a connection reset), or after a `5xx` without `Idempotency-Key-Status: executed` (for example, a `502` or `504` from a load balancer, or a `5xx` marked `ignored`). The write may have run, and if the server didn't honour the key, a retry would run it again. The client throws at once, with `outcomeIsUnknown()` set to `true`. For the same reason, once a write may have run, the client stops retrying it as soon as a response says `Idempotency-Key-Status: ignored`, even a `429`.

Other errors are not retried. A redirect on a write is not followed: it results in a `SeatsioException`.

The wait between retries grows exponentially and is randomized (jitter), so that concurrent clients don't retry in lockstep. When the response has a `Retry-After` header in seconds, the client waits at least that long. If `Retry-After` is more than 30 seconds (for example, when a daily limit was reached), the client doesn't wait and throws the exception for that response right away.

By default the client retries a `429` or an `IDEMPOTENCY_KEY_IN_USE` up to 5 times, and any other failure up to 2 times, before giving up. Both kinds of retry count towards the 5, but a `429` or an `IDEMPOTENCY_KEY_IN_USE` doesn't use up the 2 retries of other failures. It stops retrying when its thread is interrupted, and keeps the interrupt flag set. When it gives up, it throws the exception for the last attempt, with the I/O exception as its cause when no response arrived or it was cut off: a `RateLimitExceededException` (a subclass of `SeatsioException`) for a `429`, a `SeatsioException` otherwise.

To change the maximum number of retries of a `429` or an `IDEMPOTENCY_KEY_IN_USE`, create the `SeatsioClient` as follows:

```java
SeatsioClient client = new SeatsioClient(Region.EU, <WORKSPACE SECRET KEY>).maxRetries(3);
```

`maxRetries` can't be more than 5: a higher value counts as 5. With at most 6 attempts, each waiting at most 30 seconds before it starts, every retry of a write is sent well within the 10 minutes the server keeps its key. Other failures are retried at most 2 times, or fewer when `maxRetries` is lower. Passing in 0 disables automatic retries completely.

### Unknown outcome

If `e.outcomeIsUnknown()` is `true`, the write may or may not have been executed. Check whether it was (for example, look the event up) before you call it again: a new call gets a new key, so the server executes it again.

`outcomeIsUnknown()` is `true` when an attempt's response was lost, or was a `5xx`, a redirect or `IDEMPOTENCY_KEY_IN_USE`, and no later attempt got a definite answer from a server that honoured the key. It is `false` when the server decided on the request (for example, a validation error), or when no attempt can have reached the server. A `401`, `403` or `407` on a retry leaves it `true`: an authentication check or a proxy answered before the request reached the write. So does any other `4xx` on a retry that has no `Idempotency-Key-Status` header, or has it set to `ignored`: such an answer doesn't come from a server that checked the key, so it says nothing about the earlier attempt. Reads never have an unknown outcome.

## Multi-threading

It's perfectly fine to re-use an instance of `SeatsioClient` in different threads. All methods are thread-safe.

## Connection pooling

We manage a connection pool under the hood, to avoid having to reconnect to the seats.io server on every call. This pool supports 200 concurrent connections.

The connection pool is shared between all instances of `SeatsioClient`.

In some cases, e.g. when you're running automated test suite against a seats.io stub, it may be useful to reset the connection pool between tests. 
To do so, call `seatsioClient.reinitializeHttpConnectionPool()`.  
