---
title: "Native, but Not That Native: Quarkus LangChain4j 2.0 on Quarkus 4"
description: "What's new in Quarkus LangChain4j 2.0, the version of the extension for Quarkus 4: AI services and agents written as CDI beans with native methods, context compaction, a mock model server for tests, and what to check before you migrate."
tags: [java, quarkus, langchain4j, ai]
author: Loïc
draft: true
---
<!-- TODO(Loïc): add a cover image (image: quarkus-langchain4j-2-cover.jpg) and remove draft: true -->

In my series on LangChain4j agentic patterns, I used plain LangChain4j everywhere, and at the end I told you: if you're on Quarkus, please use the Quarkus LangChain4j extension. I'm a big Quarkus fan, so take that as it may. But it would be a bit strange to say that and never show you what it looks like.

Good timing: a few days after [Quarkus 4.0](/posts/quarkus-4-is-here-what-changes-what-breaks-and-why-you-should-care/), Quarkus LangChain4j 2.0.0 was released, on November 28. It's the version of the extension for Quarkus 4. In my Quarkus 4 article, I said the AI part of 4.0 was mostly on the developer-experience side. This is the other side: what changes when you write AI features in a Quarkus 4 application.

<!-- TODO(Loïc): a personal opener would fit here, e.g. your first upgrade of a project to 2.0. -->

Let's be honest from the start: 2.0 is not a big rewrite. The Quarkus 4 roadmap mentioned a non-blocking LangChain4j, and I don't see it in this release. Your interface-based AI services keep working. Most of what breaks comes from Quarkus 4 itself. But a few new things are worth a look, and one of them changes how you write agents.

## What You Get

The numbers first:

| | 1.15.x | 2.0.0 |
|---|---|---|
| Quarkus | 3.40 | 4.0 |
| LangChain4j | 1.23.0 | 1.24.0 |
| `langchain4j-agentic` | 1.23.0-beta33 | 1.24.0-beta34 |
| Java | 17 | 21 |

If you stay on Quarkus 3 for now, 1.15 is your line. There's a maintenance branch and fixes are still backported to it. And 2.1.0.CR1 is already out, with LangChain4j 1.25.0. I'll come back to it at the end.

## AI Services as Classes

Until now, an AI service was always an interface. You declared methods, annotated them, and Quarkus generated the implementation. That's still the case. But since 2.0, `@RegisterAiService` also works on a class:

```java
@RequestScoped
@RegisterAiService(tools = RescueTools.class)
public class NightPhone {

    @Inject
    MissionRepository missions;

    @SystemMessage("You answer the Barkville night phone.")
    @UserMessage("\{question}")
    @Transactional
    public native String answer(@MemoryId String callerId, String question);

    public String answerAndLog(String callerId, String question) {
        String answer = answer(callerId, question);
        missions.logCall(callerId, question, answer);
        return answer;
    }
}
```

Yes, `native`. The keyword Java has had since forever, the one you probably only saw in JNI code. A native method has no body, and here, the extension provides that body at build time. And despite the title, it has nothing to do with GraalVM native images.

That makes your AI service a real CDI bean. You can inject other beans in it, use `@PostConstruct`, put interceptors like `@Transactional` on the AI method, and write normal methods next to it. With an interface, that code had to live in another bean that called the AI service.

The rules, enforced at build time:

- The class needs a no-arg constructor. An `@Inject` constructor is rejected, so inject fields instead.
- At least one `native` method, and none of them private, static or final.
- `@Tool` methods on the class itself aren't supported yet. Keep your tools in a separate bean, as before.
- The default scope is `@RequestScoped`.
- Call a native method on an instance you created with `new`, and you get an `IllegalStateException`. It only works on the bean the container gives you.

You might say, "Yeah, okay, but is the interface form dead?" No. If your AI service is just a prompt and a method, the interface is still shorter. I'd use a class when the service needs other beans or extra logic around the model call.

## Agents as Beans

The same idea goes further with agents, and that's the part I like the most. In the series, every agent was an interface, and every helper (exit condition, activation condition, model supplier) was a static method. I said at the time that it was the downside of the declarative API: anything a static method needs has to be reachable statically. With Quarkus LangChain4j 2.0, an agent can be a class:

```java
@ApplicationScoped
public class Sniff {

    @UserMessage("You're Sniff, the tracker. Find where {{duckling}} was last seen.")
    @Agent(description = "Tracks a lost duckling", outputKey = "sighting")
    @ModelName("cheap")
    public native String search(@V("duckling") String duckling);
}

@ApplicationScoped
public class DucklingSearch {

    @Inject
    RescueBudget budget;

    @LoopAgent(outputKey = "sighting", subAgents = { Sniff.class, Zoom.class })
    public native String search(@V("duckling") String duckling);

    @ExitCondition
    boolean done(@V("sighting") String sighting) {
        return sighting != null || budget.exhausted();
    }
}
```

Then you inject it like any other bean:

```java
@Inject
DucklingSearch search;
```

You don't write any builder or wiring code. The extension discovers the agents at build time from the LangChain4j annotations you already know: `@Agent`, `@SequenceAgent`, `@LoopAgent`, `@SupervisorAgent`, `@PlannerAgent`, `@Decide` and the others.

Look at the exit condition. It's an instance method, and it uses an injected bean. That's exactly the limitation I mentioned in the series. Helper methods can also use interceptors, so a `@Transactional` activation condition is possible, even if I'd think twice before putting a database call in something that can be evaluated several times per run.

A few more things to know:

- Without a scope annotation, an agent class is `@ApplicationScoped`. `@Dependent` is rejected.
- A `@RequestScoped` agent gets its own `AgenticScope` per bean instance. When the request ends, the scope and its chat memories are thrown away. That's a nice way to make sure two users never share a run.
- `@ModelName("cheap")` picks a named model from your configuration, like `quarkus.langchain4j.cheap.chat-model.provider=ollama`. The model choice from my [production article](/posts/agents-in-production-observability-model-routing-and-resilience-with-langchain4j/) becomes configuration. If you need to choose per call, a `@ChatModelSupplier` method still works, and now it can be an instance method too.
- The threshold of a decision agent can come from configuration: `quarkus.langchain4j.agentic.decision-agent."hurt-check".threshold=0.7`. So you can tune it per environment without touching the code.
- A2A and MCP client agents (`@A2AClientAgent`, `@McpClientAgent`) are supported, as interfaces.

The interface form with static helpers still works. If you have agents from 1.x, you don't have to rewrite them.

## Context Compaction

This is the other big feature, and it comes as a new extension:

```xml
<dependency>
    <groupId>io.quarkiverse.langchain4j</groupId>
    <artifactId>quarkus-langchain4j-context-compaction</artifactId>
</dependency>
```

The problem is one you know if you've built a chatbot that people actually use. The conversation grows, the chat memory grows with it, and one day you hit the context window of the model. Until now, the usual answer was a message window: keep the last twenty messages and forget the rest. Like a goldfish going around its bowl, the bot forgets what you told it ten minutes ago.

Compaction keeps the full history in the `ChatMemoryStore`, and only reduces what's sent to the model, to fit a token budget. The minimum configuration is the size of the context window:

```properties
quarkus.langchain4j.compaction.budget.context-window=128000
quarkus.langchain4j.compaction.budget.trigger-ratio=0.8
quarkus.langchain4j.compaction.budget.target-ratio=0.6
```

When the conversation reaches 80% of the window, the extension compacts it down to 60%. How it compacts is a strategy. The default is a pipeline:

```properties
quarkus.langchain4j.compaction.pipeline.steps=tool-output-pruning,duplicate-collapse,rolling-summary,token-window
quarkus.langchain4j.compaction.summary.model-name=cheap
```

First it removes old tool outputs, which are often the biggest messages. Then it collapses duplicates, summarizes older parts of the conversation, and as a last resort cuts by tokens. The summary uses a model, so point it to a cheap one. Tokens are not free, and summarizing to save tokens with your most expensive model would be a bit ironic.

There are other strategies (anchored summaries, time decay, relevance), and you can define profiles with `quarkus.langchain4j.compaction.profiles."triage".*` and select one with `@CompactionProfile("triage")` on an AI service. Pruned tool outputs aren't lost either: the model can read them back through a tool if it needs them.

Traps:

- Compaction is experimental. Expect the configuration to move.
- If you declared your own `ChatMemoryProvider`, compaction steps aside. Check that before wondering why nothing happens.
- A method returning `TokenStream` called on the event loop throws an `IllegalStateException` when compaction is on. Use `@Blocking`, or return a `Multi`.

There's also a Dev UI card that shows what was compacted, and an evaluation module (`quarkus-langchain4j-testing-evaluation-compaction`) to compare strategies on your own conversations. I'd use it: which strategy works best depends on what your users talk about, and you won't guess it.

## A Fake Model for Your Tests

Testing AI services has always been a bit painful. Call the real model and your tests are slow, cost money and give a different answer every time. Mock the `ChatModel` bean and you don't test much of the extension.

2.0 adds a mock model server. It's a Dev Service: an HTTP server started for your tests, and every model of your application is pointed at it. You switch it on in the test profile:

```properties
%test.quarkus.langchain4j.mock-api.enabled=true
```

In your test, you inject the `MockModelServer` and queue the answers you want, for chat models but also for decision, embedding, moderation and scoring models. Your AI service goes through the whole extension, with the real HTTP client, and gets a predictable answer.

That way you test what usually breaks: the configuration, the prompt templates, the tools wiring. The model's answer is the one thing you don't want to test in a unit test anyway.

## Streaming and Tools

One smaller change. `quarkus.langchain4j.ai-service.execute-tools-concurrently` runs the tools requested by the model in parallel. Before 2.0, it only worked for methods that don't stream. Now it also works for methods returning `Multi` or `TokenStream`, and the waiting happens on a virtual thread. If you disabled virtual threads, it falls back to a dedicated thread pool.

## Before You Migrate

If you've read my [Quarkus 4 article](/posts/quarkus-4-is-here-what-changes-what-breaks-and-why-you-should-care/), you know most of the work is in Quarkus itself. For the extension, here's what I'd check:

- You need Java 21 and Quarkus 4.0. The extension won't run on anything older.
- The extension moved to Jackson 3 with Quarkus. If you customized the `ObjectMapper` used for your structured outputs, port that code to the new packages.
- Check your embedding store. The Hibernate ORM, Neo4j and Qdrant stores are missing from 2.0.0 and 2.1.0.CR1, because they don't build with Quarkus 4 yet. Their documentation pages are still online, which is misleading. If your RAG uses one of them, you'll have to wait or switch.
- An `@McpToolBox` pointing to an MCP client that isn't configured now fails the build. And the old HTTP/SSE transport isn't supported anymore, use `streamable-http`.
- On watsonx, the `length-penalty` and `repetition-penalty` properties were removed.

There's no migration guide for the extension, so don't look for one. The good news: the core configuration properties didn't change, so most applications should only need the Quarkus 4 migration.

## What's Coming in 2.1

2.1.0.CR1 came out on December 13, with LangChain4j 1.25.0. A few things in it:

- Better observability: the AI service arguments and results on the span, and cache and reasoning tokens on chat model spans.
- The agentic Dev UI shows the topology and the executions better, and an agent's own activation condition is now respected.
- An Infinispan chat memory store.
- `@Tool(description = ...)` is supported, and tools are found on overridden and abstract methods.
- A rename to watch: `quarkus-langchain4j-chat-scopes-websocket` becomes `quarkus-langchain4j-chat-routes-websocket`.

The decision agents and planners from my [decision agents article](/posts/yes-no-or-maybe-decision-agents-routers-and-cascades-with-langchain4j/) are already in 2.0, since they arrived before LangChain4j 1.24. My follow-up articles target LangChain4j 1.25.1, so 2.1 gets you closer to what I used. If you rely on compensation, check that the final 2.1 ships 1.25.1 or later.

## Wrap Up

Three things to remember, only three:

1. 2.0 is the extension for Quarkus 4. It's not a rewrite: your interface-based AI services and agents keep working, and most of the migration is Quarkus 4 itself.
2. AI services and agents can now be CDI classes with `native` methods. Helpers become instance methods, so they can use injected beans.
3. Check your embedding store before you upgrade. Hibernate ORM, Neo4j and Qdrant aren't there yet.

<!-- TODO(Loïc): if you port the Devoxx demo to 2.0, link the branch here. -->

The [Quarkus LangChain4j documentation](https://docs.quarkiverse.io/quarkus-langchain4j/dev/) covers all of this, and the [release notes](https://github.com/quarkiverse/quarkus-langchain4j/releases/tag/2.0.0) list every change. If you try the class-based agents, let me know how it goes. I'm curious to see what people do with an exit condition that can inject anything.
