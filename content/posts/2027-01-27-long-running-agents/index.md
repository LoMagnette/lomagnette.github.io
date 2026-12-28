---
title: "Pause Tonight, Resume Tomorrow: Long-Running Agentic Systems with LangChain4j"
description: "The last follow-up to my Devoxx series on LangChain4j agentic patterns: persisting the AgenticScope to survive restarts and resume after a human answers, sharing context between agents, streaming the final answer, and the supervisor's context and response strategies."
tags: [java, langchain4j, ai]
author: Loïc
draft: true
---
<!-- TODO(Loïc): add a cover image (image: long-running-cover.jpg) and remove draft: true -->

In my Devoxx demos, every run lasted a few seconds. Even in the [human-in-the-loop](/posts/langchain4j-agentic-workflows-from-ai-calls-to-multi-agent-systems-in-java/) demo, the answer came while the run was still waiting for it. Real approvals don't work like that. Officer Jo approves risky digs, but Officer Jo goes home at night. The approval might come tomorrow morning, after a deployment and two restarts.

<!-- TODO(Loïc): a personal opener would fit here, e.g. a client process waiting days for a manager's approval. -->

This is the last of my follow-ups on the series. It covers what you need when an agentic system runs longer than one request: persisting the `AgenticScope`, resuming after a restart, letting agents see what the others said, streaming the final answer, and the two strategies of the supervisor I never showed.

Most of this already existed when I gave the talk. I just didn't have the time. The code targets `langchain4j-agentic` 1.25.1-beta35.

## Give the Run an Identity

Everything starts with `@MemoryId`. Without it, the scope of a run is ephemeral: it's created at the start and thrown away at the end. With a memory id on the root method, the scope belongs to that id, and you can come back to it.

```java
public interface RoseRescue extends AgenticScopeAccess {
    @Agent
    ResultWithAgenticScope<String> rescue(@MemoryId String missionId, @V("mission") String mission);
}
```

Two other things in there. Extending `AgenticScopeAccess` gives you methods to read, evict and delete the scope of a mission. And returning `ResultWithAgenticScope` instead of a plain `String` gives you the result, the scope, and whether the run is suspended. We'll need that.

Without a store, a scope with a memory id lives in memory until you evict it. That's enough for a conversation in one JVM. To survive a restart, you need a store.

## Persisting the Scope

`AgenticScopeStore` is a small interface: save, load, delete, and list the keys. LangChain4j serializes the scope to JSON for you with `AgenticScopeSerializer`, so a store can be very simple:

```java
public class JdbcAgenticScopeStore implements AgenticScopeStore {

    @Override
    public boolean save(AgenticScopeKey key, DefaultAgenticScope scope) {
        upsert(key.agentId(), key.memoryId().toString(), AgenticScopeSerializer.toJson(scope));
        return true;
    }

    @Override
    public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
        return find(key.agentId(), key.memoryId().toString()).map(AgenticScopeSerializer::fromJson);
    }

    // delete(...) and getAllKeys() are just as boring
}
```

Since 1.25, you can give a store to one agentic system directly:

```java
RoseRescue rescue = AgenticServices.sequenceBuilder(RoseRescue.class)
        .subAgents(plan, approval, act)
        .outputKey("status")
        .agenticScopeStore(new JdbcAgenticScopeStore(dataSource))
        .build();
```

Before that, the store was global, set with `AgenticScopePersister.setStore(...)` or found through the ServiceLoader. That still works, but a store per system is much easier to reason about.

The interesting part is when the scope is saved: after every sub-agent. The planner saves its position with it. So if the JVM crashes in the middle of a sequence, the next call with the same memory id skips the agents that already finished and continues from there.

"Continues" deserves a caveat. An agent that was running when the process died runs again. Resuming is at least once, not exactly once. If that agent sends an email, the email might be sent twice. Make those steps idempotent, or put them behind a human approval.

### What gets saved

The scope is serialized to JSON, so your values must be serializable. For your own types, you have to allow them explicitly, once, before anything is loaded:

```java
AgenticScopeSerializer.registerForDeserializationPackageOf(Mission.class);
```

Forget it and you get an `UnserializableAgenticScopeException` whose message tells you what to register. That's an allowlist, and it's there for security: deserializing arbitrary classes from a database is how you end up in a CVE.

Some things are never saved: running async results, token streams, proxies. And watch the key. It's made of the root interface's fully qualified name and the memory id. Rename or move the interface, and your saved missions are orphaned.

## Suspend Tonight, Resume Tomorrow

Now Officer Jo. In the series, the human-in-the-loop step blocked until someone answered. To suspend instead, the response provider returns a `SuspendedResponse`:

```java
var approval = AgenticServices.humanInTheLoopBuilder()
        .description("Officer Jo approves anything risky")
        .outputKey("approved")
        .responseProvider(scope -> new SuspendedResponse<>("officer-jo"))
        .build();
```

The run stops, the scope is saved, and the call returns with `suspended()` set to true. Tomorrow morning, after two restarts, Officer Jo answers:

```java
AgenticScope scope = rescue.getAgenticScope("mission-42");   // loaded from the store
scope.completePendingResponse("officer-jo", "yes");
String status = rescue.rescue("mission-42", mission).result(); // continues after the approval
rescue.deleteAgenticScope("mission-42");                       // done, clean up
```

You call the same method again with the same memory id, and it resumes after the approval step.

Traps:

- `SuspendedResponse` lives in an `internal` package, but it's what the documentation uses. Expect it to move.
- `ResultWithAgenticScope` also has a `completePendingResponse` method, but it only works in the JVM that suspended. After a restart, go through the scope, as above.
- Completing the response only changes the scope in memory. Nothing is saved until you call the method again, so do both on the same node.
- Without a memory id, there's nothing to resume.

## Let Agents See What the Others Said

By default, agents only share what's in the scope: outputs, under keys. They don't see each other's conversations. Sometimes you want more. Doc gives better advice if he knows everything Sniff found, beyond the one-line summary Sniff wrote in the scope.

`summarizedContext` does that:

```java
var doc = AgenticServices.agentBuilder(DocFirstAid.class)
        .chatModel(model)
        .outputKey(FirstAid.class)
        .summarizedContext("sniff", "zoom")
        .build();
```

Before Doc is called, LangChain4j takes the exchanges of Sniff and Zoom in this run, asks the model to summarize them, and adds the summary to Doc's request.

Let's be honest about the cost: that's one extra model call every time Doc runs. If you only need one value, put it in the scope and read it with `@K`. It's free. And only the last question and answer of each agent are shared. Tool calls and intermediate messages stay private.

If you want to build the context yourself, there's also `context(scope -> ...)`, where you return whatever text you want.

## Streaming the Final Answer

When a user is waiting, you want the answer to appear as it's written. An agent can return a `TokenStream`, with a streaming model:

```java
public interface DocAnswers {
    @Agent(description = "Answers the caller", outputKey = "answer")
    @UserMessage("Answer the caller with this first aid advice: {{firstAid}}")
    TokenStream answer(@V("firstAid") String firstAid);

    @StreamingChatModelSupplier
    static StreamingChatModel model() {
        return STREAMING_MODEL;
    }
}
```

The catch: only the last step streams to the caller. In a sequence, it's the last agent. In a conditional, the branch that was picked. Everywhere else, in loops, parallel blocks, or under a supervisor, the stream is consumed on the spot, because the next agent needs the full text anyway. So streaming makes the end of the run feel faster, not the whole run.

Two more: the root method must return `TokenStream` too, and its last agent must actually stream. And a token stream is never saved in a persisted scope.

## The Supervisor's Two Strategies

In [the first article](/posts/langchain4j-agentic-workflows-from-ai-calls-to-multi-agent-systems-in-java/), I said the supervisor gives you almost no control. That's mostly true, but there are two knobs I never showed.

The context strategy decides what the supervisor remembers between steps. `CHAT_MEMORY`, the default, keeps the last messages. `SUMMARIZATION` keeps a summary of what the sub-agents did, and `CHAT_MEMORY_AND_SUMMARIZATION` keeps both. The summary is an extra model call on every planning step, so use it when runs are long, not by default.

The response strategy decides what the supervisor returns. `LAST`, the default, returns the output of the last sub-agent. `SUMMARY` returns the answer the supervisor wrote when it decided it was done. `SCORED` asks the model to compare both and returns the better one, for one more call per run.

```java
SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
        .chatModel(plannerModel)
        .subAgents(sniff, doc, zoom)
        .contextGenerationStrategy(SupervisorContextStrategy.SUMMARIZATION)
        .responseStrategy(SupervisorResponseStrategy.SUMMARY)
        .maxAgentsInvocations(10)
        .build();
```

Keep `maxAgentsInvocations`. When it's reached, the supervisor returns the last response it has, done or not. And the built-in `SupervisorAgent` interface has no memory id, so like a goldfish going around its bowl, it forgets everything after each call. For a supervisor you can talk to over several requests, declare your own interface with `@MemoryId`.

## Wrap Up

That's the end of the follow-ups. Three things to remember, only three:

1. A memory id gives a run an identity, and a store makes it survive restarts. The scope is saved after every agent, and resuming is at least once.
2. Suspending is a `SuspendedResponse`, resuming is the same call with the same memory id. Do both on the same node.
3. Shared context, summarization and scored responses all cost an extra model call. Use the scope when one value is enough.

<!-- TODO(Loïc): link a demo branch if you add one. -->

Persistence has a lot more options than I could fit here, and the [agentic tutorial](https://docs.langchain4j.dev/tutorials/agents/) goes into more detail. Same warning as before: when I wrote this, the docs already described features of the next release, like checkpoints and an in-memory store. Check them against your version.

And if you made it through the series and the follow-ups, thank you. If you build something with these, I'd love to hear about it. Come chat with me on social media, or at the next BeJUG meetup.
