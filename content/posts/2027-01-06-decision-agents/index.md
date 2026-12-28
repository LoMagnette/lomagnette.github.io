---
title: "Yes, No or Maybe: Decision Agents, Routers and Cascades with LangChain4j"
description: "A follow-up to my Devoxx series on LangChain4j agentic patterns: decision agents that answer with probabilities instead of text, and the three planners built on them, the decision router, the confidence cascade and the decision scheduler."
tags: [java, langchain4j, ai]
author: Loïc
draft: true
---
<!-- TODO(Loïc): add a cover image (image: decision-agents-cover.jpg) and remove draft: true -->

Right after my Devoxx deep dive, Mario Fusco showed something that wasn't in my slides: a router that asks a decision model which agent should run next. In all my demos, that was a lambda. I mentioned it in passing in [the last article of the series](/posts/agents-in-production-observability-model-routing-and-resilience-with-langchain4j/) and promised to come back to it. So here we are.

<!-- TODO(Loïc): a personal opener would fit here, e.g. a moment where you only needed a yes or no from a model and got a paragraph instead. -->

Everything here landed in the agentic module after the talk, and it all revolves around one idea: sometimes all you need from a model is a decision. We'll look at decision agents, then at the three planners built on top of them: the decision router, the confidence cascade and the decision scheduler.

If agents, the `AgenticScope` and planners are new to you, start with [my introduction to LangChain4j agentic workflows](/posts/langchain4j-agentic-workflows-from-ai-calls-to-multi-agent-systems-in-java/). I'll assume you've read it.

The code targets `langchain4j-agentic` 1.25.1-beta35. Everything in this article is marked `@Experimental`, so expect names to move.

## Why a Decision Model?

Every time I wanted a decision from an LLM in the series, I did the same thing: ask a chat model, have it return an enum, and hope it doesn't answer "Hurt" when I expected "hurt". It works, but you're still asking a model that writes text to pick from a list, and you never know how sure it was.

A decision model is a different kind of model. You give it a question and the possible answers, and it gives you back an answer with a probability. There's no text to parse, so you won't get "As an AI, I think the answer is probably yes".

Two providers ship one in 1.25:

- `OpenAiDecisionModel` (in `langchain4j-open-ai`) calls OpenAI's Decisions API.
- `OllamaDecisionModel` (in `langchain4j-ollama`) calls Ollama's decision endpoint. It needs Ollama 0.35 or later and a dedicated decision model like Nimble. Your usual chat model won't work here.

Since the whole series runs on a local model, I'll use the Ollama one:

```java
DecisionModel decisionModel = OllamaDecisionModel.builder()
        .baseUrl("http://localhost:11434")
        .modelName("nimble") // ollama pull nimble
        .build();
```

You don't need the agentic module to use a decision model. Core LangChain4j has `DecisionServices`, the decision equivalent of AI Services. What the agentic module adds is the ability to make one an agent, and to use it inside planners.

## Decision Agents: One Question, One Answer

A decision agent is an agent whose implementation is a single call to a decision model. It has no prompt template, no chat memory and no tools. You describe the question with `@Decide`, and the return type tells LangChain4j what kind of answer you want.

Back in Barkville, the night phone rings. Before Doc picks up, we want to know one thing: is someone hurt?

```java
public record Call() implements TypedKey<String> {}
public record SomeoneHurt() implements TypedKey<Boolean> {}

public interface HurtCheck {
    @Decide("Does the caller describe someone who is injured?")
    @Agent(description = "Checks whether a call is about an injury", typedOutputKey = SomeoneHurt.class)
    boolean check(@K(Call.class) String call);
}

var hurtCheck = AgenticServices.decisionAgentBuilder(HurtCheck.class)
        .decisionModel(decisionModel)
        .threshold(0.7)
        .build();
```

The model returns a probability that the answer is yes, and the agent compares it with the threshold. Here, the agent writes `true` only if the model is at least 70% sure. The default is 0.5.

A `boolean` is the simplest answer, but not the only one:

- `YesNoAnswer` gives you the probability itself, so you can decide later.
- An enum turns the question into a choice between its constants. The `@Description` on each constant is sent to the model, so that's where you explain what each option means.
- `Choice<E>` gives you the chosen constant and the probability of every option.
- `Scale<E>` is for ordered answers, like `LOW, MEDIUM, HIGH`, and gives you a mean and the most likely level.
- A record whose fields are of these types asks several questions in one call.

The declarative version works the same way. The model comes from a `@DecisionModelSupplier` method, and if you want the threshold to change per call, a `@DecisionThresholdSupplier`:

```java
public interface HurtCheck {
    @Decide("Does the caller describe someone who is injured?")
    @Agent(description = "Checks whether a call is about an injury", typedOutputKey = SomeoneHurt.class)
    boolean check(@K(Call.class) String call);

    @DecisionModelSupplier
    static DecisionModel model() {
        return DECISION_MODEL;
    }
}
```

A few traps to know:

- The `ChatModel` you pass to `createAgenticSystem` doesn't apply to decision agents. Forget the `@DecisionModelSupplier` and the build fails.
- A threshold only makes sense for a `boolean` answer. Set one on an enum and the build fails too, which is better than being silently ignored.
- If you persist your scope (more on that in a later article), `boolean` and enum answers survive. A `DecisionResult` or a record holding `Choice` fields is dropped when the scope is serialized, without an error.

## The Decision Router: Ask Who Should Answer

In the series, routing was always a good old lambda: read a category from the scope, pick an agent. The decision router replaces the lambda with a question to the decision model.

```java
public interface NightPhone {
    @Agent
    String answer(@V("call") String call);
}

NightPhone phone = AgenticServices.plannerBuilder(NightPhone.class)
        .subAgents(doc, rose, officerJo)
        .outputKey("response")
        .planner(() -> new DecisionRouterPlanner(decisionModel))
        .build();
```

The planner builds one choice question. The options are the sub-agents, described by their `description`. The model picks one, the planner invokes it, and its output is the answer.

You don't ask your plumber about your health, and the router needs to know who the plumber is. So your agent descriptions are now your routing prompt. "Doc" won't help the model much. "Gives first aid and medical advice" will.

There's a second mode. Give the router an activation threshold and it asks a yes/no question per agent instead of a single choice: "Is Doc relevant for this call? Is Rose?". Every agent above the threshold runs, in parallel, and you get back a map of results keyed by agent name:

```java
public interface NightPhone {
    @Agent
    Map<String, Object> answer(@V("call") String call);
}

NightPhone phone = AgenticServices.plannerBuilder(NightPhone.class)
        .subAgents(doc, rose, officerJo)
        .outputKey("responses")
        .planner(() -> new DecisionRouterPlanner(decisionModel, 0.6))
        .build();
```

It's still one call to the decision model, just with more questions in it. A swollen ankle in the town square can wake up Doc and Officer Jo at the same time.

Two things to know. In threshold mode, the answer can be an empty map: no agent was relevant enough. That's not an error, so check for it. And note the `() ->`: a planner instance can only be used once, so always pass a supplier.

The router existed in a first form when I gave the talk, but it changed a lot since. The most useful change: it now respects activation conditions. If only one agent is active, it's invoked directly, without asking the model anything. And if none is, no call is made at all.

## The Confidence Cascade: Start Cheap, Escalate When Needed

In [the last article](/posts/agents-in-production-observability-model-routing-and-resilience-with-langchain4j/), I chose a cheap or a strong model before the call, based on a classifier. The confidence cascade does it after the call: try the cheap agent first, check the answer, and only escalate if it isn't good enough.

```java
public interface AskDoc {
    @Agent
    String ask(@V("question") String question);
}

AskDoc doc = AgenticServices.plannerBuilder(AskDoc.class)
        .subAgents(docOnSmallModel, docOnStrongModel)
        .outputKey("answer")
        .planner(() -> new ConfidenceCascadePlanner(decisionModel, 0.8,
                "the answer gives the caller a concrete next step"))
        .build();
```

The sub-agents are the tiers, in declaration order, and you need at least two. The planner calls the first tier, then asks the decision model one yes/no question: does this answer address the request? It sends the original inputs plus the answer as `candidateAnswer`, and your criterion if you gave one. If the probability is above 0.8, done. Otherwise, next tier.

The last tier is never graded. If you reach it, its answer is the answer, good or bad.

Let's be honest about the cost. When the first tier is good enough, you paid for one cheap call and one decision call. When it isn't, you paid for every tier you went through plus a grading call between each, and all of it runs one after the other. A cascade is a good deal only if the cheap tier is right most of the time. If your first tier fails half the time, you're paying twice for the same answer.

And watch the name: the planner writes `candidateAnswer` for the grading question. If one of your own inputs is called `candidateAnswer`, it refuses to start.

## The Decision Scheduler: Who's Most Useful Next?

The last one is the most agentic of the three, and the closest to what we saw with [peer-to-peer and blackboard](/posts/when-the-state-is-the-boss-peer-to-peer-and-blackboard-agents-with-langchain4j/). You give the scheduler a goal and a team. At every step, it asks the decision model two things: is the goal reached? And for each agent that can run, how useful would it be right now?

```java
public interface LostDuckling {
    @Agent
    String find(@V("report") String report);
}

LostDuckling search = AgenticServices.plannerBuilder(LostDuckling.class)
        .subAgents(sniff, zoom, dig, mergeFindings)
        .outputKey("location")
        .planner(() -> DecisionSchedulerPlanner.builder()
                .decisionModel(decisionModel)
                .goal("We know where the duckling is")
                .goalThreshold(0.8)
                .activationThreshold(0.5)
                .maxInvocations(6)
                .build())
        .build();
```

Usefulness is a scale question. By default the levels are `USELESS`, `MARGINAL`, `USEFUL` and `ESSENTIAL`. The planner runs the most useful agent, then asks again. It stops when the goal probability passes `goalThreshold`, when no agent is useful enough to pass `activationThreshold`, or after `maxInvocations` steps. That last one is your budget. Please don't remove it.

An agent is a candidate only when all its inputs are in the scope. Once it ran, it waits until another agent writes something it reads. Same idea as peer-to-peer: the state is still the boss.

The traps:

- The decision model can't invent arguments. Every sub-agent must find its inputs in the scope.
- The model isn't told which agents already ran. It only sees the outputs in the scope. An agent without an output key is invisible to it.
- When it stops and the output key is empty, you get an `IllegalStateException`. Catch it if you want a fallback answer. Like I said about the blackboard: "it stopped" is not "it worked".
- Both thresholds depend on the model. The values that work with Nimble won't be the right ones with another model. You'll have to tune them.

## Activation Conditions Everywhere

There's also a smaller change that helps with all three planners. When I gave the talk, an activation condition only existed on the branches of a conditional workflow. Now every builder has one, including decision agents:

```java
var doc = AgenticServices.agentBuilder(DocFirstAid.class)
        .chatModel(model)
        .outputKey(FirstAid.class)
        .activationCondition("someone is hurt", scope -> Boolean.TRUE.equals(scope.readState(SomeoneHurt.class)))
        .build();
```

In the declarative API, `@ActivationCondition` without a value now applies to the agent that declares it, whatever its kind.

When the condition is false, the agent is skipped: nothing is written, and planners see it as skipped. Combine that with a decision agent writing `SomeoneHurt`, and you have a model deciding with a probability, and plain Java deciding what to do with it. That's the split I like.

Two traps: the condition can be evaluated several times per run, so keep it cheap and without side effects. And a condition that throws an exception counts as active during planning, then fails when the agent is invoked.

## When Should You Use a Decision Model?

Use one when the answer is a choice from a closed list and you care about how sure the model is. Routing, triage, "is this answer good enough", "is this suspicious". In all those cases, a probability is more useful than a paragraph, and a threshold is easier to discuss with your team than a prompt.

Don't use one when you need text, reasoning you can show to a user, or a tool call. And don't use one when good old Java can decide. If the category is already in the scope as an enum, a lambda costs nothing and never hallucinates.

Also, remember that a decision model is one more model to run and to pay for. The router calls it on every run, the scheduler on every step, and the cascade between every tier. Tokens are not free.

## Wrap Up

Three things to remember, only three:

1. A decision model answers a closed question with a probability. Make the threshold explicit, and tune it for your model.
2. The router, the cascade and the scheduler replace hand-written routing with decisions. Your agent descriptions become the prompt, so write them for the model.
3. Keep plain Java in charge where you can. An activation condition costs nothing, so only ask the decision model what Java can't decide.

None of this was in my Devoxx demos, so there's no puppy repository for it yet. <!-- TODO(Loïc): link a demo branch if you add one. --> The [agentic tutorial in the LangChain4j documentation](https://docs.langchain4j.dev/tutorials/agents/) has examples for all three planners. Watch out, the documentation sometimes describes features that aren't released yet: when I wrote this, it showed a fallback strategy for the cascade that 1.25.1 doesn't have.

In the next article, we'll look at what happens when things go wrong halfway: undoing what an agent already did, and the new hooks to see what your system skipped.
