package me.mzj.baton.lang.unit;

import com.fasterxml.jackson.databind.node.ArrayNode;

import java.util.List;
import java.util.Objects;

/**
 * 步骤 6.2 第 7 层 {@code unit.guide_question} 返回值模型：
 * 导出 JSON 固定键序为
 * {@code ["execution_id", "problem_id", "asking_instance_id", "asking_position", "asking_field", "fill_mode", "asked_questions", "question", "options"?]}。
 */
public record GuideQuestionResult(
        String executionId,
        String problemId,
        String askingInstanceId,
        String askingPosition,
        String askingField,
        String fillMode,
        List<String> askedQuestions,
        String question,
        ArrayNode options
) {

    public GuideQuestionResult {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(problemId, "problemId");
        Objects.requireNonNull(askingInstanceId, "askingInstanceId");
        Objects.requireNonNull(askingPosition, "askingPosition");
        Objects.requireNonNull(askingField, "askingField");
        Objects.requireNonNull(fillMode, "fillMode");
        askedQuestions = List.copyOf(Objects.requireNonNull(askedQuestions, "askedQuestions"));
        Objects.requireNonNull(question, "question");
        if ("选择".equals(fillMode)) {
            if (options == null || options.isEmpty()) {
                throw new IllegalArgumentException("fillMode=选择 时 options 必须为非空数组");
            }
            options = options.deepCopy();
        } else if ("抽取".equals(fillMode)) {
            if (options != null) {
                throw new IllegalArgumentException("fillMode=抽取 时 options 必须为 null");
            }
        } else {
            throw new IllegalArgumentException("非法的引导问题 fillMode: " + fillMode);
        }
    }
}
