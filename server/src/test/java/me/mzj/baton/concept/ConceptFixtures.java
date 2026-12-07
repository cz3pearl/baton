package me.mzj.baton.concept;

import java.util.List;

public final class ConceptFixtures {

    public static final ConceptKey GOAL_KEY = new ConceptKey("goal");
    public static final ConceptKey EFFECT_KEY = new ConceptKey("effect");

    public static final String EXPECTED_GOAL_TREE = """
            目标
              受益者
              场景（要拆，尚未建立下一层）
              作用
                现状（待定）
                期望（待定）
              限制
              资源
              方案（本阶段不拆）
              判定（待定）""";

    private ConceptFixtures() {
    }

    public static ConceptDefinition goalDefinition() {
        return new ConceptDefinition(
                GOAL_KEY,
                "目标",
                "{beneficiary}在某{scenario}下产生某种{effect}；在{restriction}和{resource}之内，通过某个{solution}实现，并且能{verdict}是否达成。",
                List.of(
                        new DescribedElement(
                                new ElementKey("beneficiary"),
                                "受益者",
                                "作用落在其身上的角色",
                                "能指出具体是哪个角色",
                                TerminationStatus.LEAF
                        ),
                        new DescribedElement(
                                new ElementKey("scenario"),
                                "场景",
                                "作用发生的情境：在什么情况下、做什么事",
                                "能重现",
                                TerminationStatus.SPLIT
                        ),
                        new LinkedElement(
                                new ElementKey("effect"),
                                "作用",
                                EFFECT_KEY,
                                1
                        ),
                        new DescribedElement(
                                new ElementKey("restriction"),
                                "限制",
                                "达成过程中不能违反的条件",
                                "每一条都能判断有没有被违反",
                                TerminationStatus.LEAF
                        ),
                        new DescribedElement(
                                new ElementKey("resource"),
                                "资源",
                                "达成目标可以动用的东西",
                                "还要获取的写明从哪里来",
                                TerminationStatus.LEAF
                        ),
                        new DescribedElement(
                                new ElementKey("solution"),
                                "方案",
                                "实现作用的做法",
                                "挂在它服务的作用下面",
                                TerminationStatus.DEFERRED
                        ),
                        new DescribedElement(
                                new ElementKey("verdict"),
                                "判定",
                                "判断某条作用有没有发生的标准",
                                "拿到结果能回答是或否；需要时间才显现的，写明观察时点",
                                TerminationStatus.UNDECIDED
                        )
                )
        );
    }

    public static ConceptDefinition effectDefinition() {
        return new ConceptDefinition(
                EFFECT_KEY,
                "作用",
                "从{current_state}到{expected_state}的可观察变化。",
                List.of(
                        new DescribedElement(
                                new ElementKey("current_state"),
                                "现状",
                                "变化的起点",
                                "只写事实，不带评价词",
                                TerminationStatus.UNDECIDED
                        ),
                        new DescribedElement(
                                new ElementKey("expected_state"),
                                "期望",
                                "变化的终点",
                                "能度量，衡量方式与现状一致",
                                TerminationStatus.UNDECIDED
                        )
                )
        );
    }

    public static ConceptCatalog catalog() {
        return ConceptCatalog.of(goalDefinition(), effectDefinition());
    }
}
