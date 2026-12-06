package me.mzj.baton.requirement;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RequirementService {

    private static final Logger log = LoggerFactory.getLogger(RequirementService.class);

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.BASIC_ISO_DATE;
    private static final Pattern REQ_CODE_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{1,31}$");
    private static final int MAX_AUTO_TITLE_LEN = 60;
    public static final int DEFAULT_PAGE_LIMIT = 50;
    public static final int MAX_PAGE_LIMIT = 200;

    private final RequirementRepository repository;

    public RequirementService(RequirementRepository repository) {
        this.repository = repository;
    }

    public record CreateRequirementCommand(
            String reqCode,
            String title,
            String rawDescription,
            String clarifiedSpec,
            String status,
            String source,
            String conversationId,
            String deliveryNote
    ) {
    }

    public record UpdateRequirementCommand(
            String title,
            String rawDescription,
            String clarifiedSpec,
            String status,
            String source,
            String conversationId,
            String deliveryNote
    ) {
    }

    public record RequirementPage(List<RequirementEntity> items, long total, int limit, int offset) {
    }

    public RequirementPage listRequirements(String status, String keyword, Integer limit, Integer offset) {
        RequirementStatus statusEnum = (status != null && !status.isBlank())
                ? RequirementStatus.fromValue(status)
                : null;
        int effectiveLimit = normalizeLimit(limit, DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT);
        int effectiveOffset = normalizeOffset(offset);
        long total = repository.count(statusEnum, keyword);
        List<RequirementEntity> items = repository.findPage(statusEnum, keyword, effectiveLimit, effectiveOffset);
        return new RequirementPage(items, total, effectiveLimit, effectiveOffset);
    }

    private static int normalizeLimit(Integer limit, int defaultLimit, int maxLimit) {
        if (limit == null) {
            return defaultLimit;
        }
        if (limit < 1) {
            throw new IllegalArgumentException("limit 必须大于等于 1");
        }
        return Math.min(limit, maxLimit);
    }

    private static int normalizeOffset(Integer offset) {
        if (offset == null) {
            return 0;
        }
        if (offset < 0) {
            throw new IllegalArgumentException("offset 不能为负数");
        }
        return offset;
    }

    public RequirementEntity getById(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Requirement not found: " + id));
    }

    public RequirementEntity getByReqCode(String reqCode) {
        if (reqCode == null || reqCode.isBlank()) {
            throw new IllegalArgumentException("reqCode must not be blank");
        }
        return repository.findByReqCode(reqCode.trim())
                .orElseThrow(() -> new NoSuchElementException("Requirement not found: " + reqCode));
    }

    @Transactional
    public RequirementEntity createRequirement(CreateRequirementCommand cmd) {
        if (cmd == null || cmd.rawDescription() == null || cmd.rawDescription().isBlank()) {
            throw new IllegalArgumentException("原始需求描述 (rawDescription) 不能为空");
        }
        String rawDesc = cmd.rawDescription().strip();
        String title = (cmd.title() != null && !cmd.title().isBlank())
                ? cmd.title().trim()
                : deriveTitle(rawDesc);
        if (title.length() > 200) {
            title = title.substring(0, 200);
        }

        String reqCode;
        if (cmd.reqCode() != null && !cmd.reqCode().isBlank()) {
            reqCode = cmd.reqCode().trim();
            if (!REQ_CODE_PATTERN.matcher(reqCode).matches()) {
                throw new IllegalArgumentException("reqCode 格式不合法: " + reqCode);
            }
            if (repository.findByReqCode(reqCode).isPresent()) {
                throw new IllegalArgumentException("需求编号已存在: " + reqCode);
            }
        } else {
            reqCode = nextReqCode(LocalDate.now());
        }

        RequirementStatus status = (cmd.status() != null && !cmd.status().isBlank())
                ? RequirementStatus.fromValue(cmd.status())
                : RequirementStatus.CAPTURED;
        RequirementSource source = (cmd.source() != null && !cmd.source().isBlank())
                ? RequirementSource.fromValue(cmd.source())
                : RequirementSource.WEB_UI;

        RequirementEntity entity = new RequirementEntity(
                null,
                reqCode,
                title,
                rawDesc,
                trimToNull(cmd.clarifiedSpec()),
                status,
                source,
                trimToNull(cmd.conversationId()),
                trimToNull(cmd.deliveryNote()),
                null,
                null
        );
        Long id = repository.insert(entity);
        log.info("Created requirement code={} source={} status={} title={}",
                reqCode, source, status, title);
        return getById(id);
    }

    @Transactional
    public RequirementEntity updateRequirement(Long id, UpdateRequirementCommand cmd) {
        RequirementEntity existing = getById(id);
        return applyUpdate(existing, cmd);
    }

    @Transactional
    public RequirementEntity updateByReqCode(String reqCode, UpdateRequirementCommand cmd) {
        RequirementEntity existing = getByReqCode(reqCode);
        return applyUpdate(existing, cmd);
    }

    @Transactional
    public void deleteRequirement(Long id) {
        RequirementEntity existing = getById(id);
        repository.deleteById(id);
        log.info("Deleted requirement id={} code={}", id, existing.reqCode());
    }

    private RequirementEntity applyUpdate(RequirementEntity existing, UpdateRequirementCommand cmd) {
        if (cmd == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        String rawDesc = existing.rawDescription();
        if (cmd.rawDescription() != null) {
            if (cmd.rawDescription().isBlank()) {
                throw new IllegalArgumentException("原始需求描述 (rawDescription) 不能为空");
            }
            rawDesc = cmd.rawDescription().strip();
        }

        String title = existing.title();
        if (cmd.title() != null) {
            if (cmd.title().isBlank()) {
                throw new IllegalArgumentException("需求标题不能为空");
            }
            title = cmd.title().trim();
            if (title.length() > 200) {
                title = title.substring(0, 200);
            }
        }

        String clarifiedSpec = cmd.clarifiedSpec() != null
                ? trimToNull(cmd.clarifiedSpec())
                : existing.clarifiedSpec();
        RequirementStatus status = (cmd.status() != null && !cmd.status().isBlank())
                ? RequirementStatus.fromValue(cmd.status())
                : existing.status();
        RequirementSource source = (cmd.source() != null && !cmd.source().isBlank())
                ? RequirementSource.fromValue(cmd.source())
                : existing.source();
        String conversationId = cmd.conversationId() != null
                ? trimToNull(cmd.conversationId())
                : existing.conversationId();
        String deliveryNote = cmd.deliveryNote() != null
                ? trimToNull(cmd.deliveryNote())
                : existing.deliveryNote();

        RequirementEntity updated = new RequirementEntity(
                existing.id(),
                existing.reqCode(),
                title,
                rawDesc,
                clarifiedSpec,
                status,
                source,
                conversationId,
                deliveryNote,
                existing.createdAt(),
                existing.updatedAt()
        );
        repository.update(updated);
        log.info("Updated requirement code={} status={} deliveryNotePresent={}",
                existing.reqCode(), status, deliveryNote != null);
        return getById(existing.id());
    }

    String nextReqCode(LocalDate date) {
        String prefix = "REQ-" + date.format(DATE_FMT) + "-";
        int nextSeq = repository.findLatestReqCodeByPrefix(prefix)
                .map(code -> {
                    String suffix = code.substring(prefix.length());
                    try {
                        return Integer.parseInt(suffix) + 1;
                    } catch (NumberFormatException e) {
                        return 1;
                    }
                })
                .orElse(1);
        return prefix + String.format("%03d", nextSeq);
    }

    static String deriveTitle(String rawDescription) {
        String firstLine = rawDescription.lines()
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .findFirst()
                .orElse("未命名需求");
        if (firstLine.length() <= MAX_AUTO_TITLE_LEN) {
            return firstLine;
        }
        return firstLine.substring(0, MAX_AUTO_TITLE_LEN) + "...";
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
