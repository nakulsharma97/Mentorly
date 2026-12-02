package com.mentorly.verification;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.common.ApiResponse;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * REST controller exposing skill verification endpoints.
 */
@RestController
@RequestMapping("/api/v1/verification")
@RequiredArgsConstructor
public class SkillVerificationController {

    private final SkillVerificationTaskRepository taskRepository;
    private final SkillVerificationSubmissionRepository submissionRepository;
    private final UserRepository userRepository;

    @GetMapping("/tasks")
    public ApiResponse<Page<SkillVerificationTask>> listTasks(
            @RequestParam(required = false) Long mentorId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100));
        Page<SkillVerificationTask> tasks = mentorId == null
                ? taskRepository.findByActiveTrue(pageable)
                : taskRepository.findByMentorId(mentorId, pageable);
        return new ApiResponse<>("Verification tasks fetched", tasks);
    }

    @PostMapping("/tasks")
    public ApiResponse<SkillVerificationTask> createTask(
            @AuthenticationPrincipal User mentor,
            @RequestBody CreateTaskRequest req) {
        SkillVerificationTask task = new SkillVerificationTask();
        task.setMentor(mentor);
        task.setSkillName(req.skillName());
        task.setTitle(req.title());
        task.setInstructions(req.instructions());
        task.setActive(req.active() == null || req.active());

        return new ApiResponse<>("Verification task created", taskRepository.save(task));
    }

    @GetMapping("/submissions")
    public ApiResponse<List<SkillVerificationSubmission>> listSubmissions(@AuthenticationPrincipal User currentUser,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        // Bounded page: submissions accumulate for the lifetime of the account.
        Pageable pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100));
        List<SkillVerificationSubmission> submissions = currentUser.getRole().name().equals("MENTOR")
                ? submissionRepository.findByTaskMentorId(currentUser.getId(), pageable)
                : submissionRepository.findByLearnerId(currentUser.getId(), pageable);
        return new ApiResponse<>("Verification submissions fetched", submissions);
    }

    @PostMapping("/tasks/{taskId}/submit")
    public ApiResponse<SkillVerificationSubmission> submitTask(
            @AuthenticationPrincipal User learner,
            @PathVariable Long taskId,
            @RequestBody SubmitTaskRequest req) {
        SkillVerificationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("Verification task not found"));

        SkillVerificationSubmission submission = new SkillVerificationSubmission();
        submission.setTask(task);
        submission.setLearner(learner);
        submission.setSubmissionText(req.submissionText());
        submission.setStatus(SubmissionStatus.PENDING);

        return new ApiResponse<>("Submission created", submissionRepository.save(submission));
    }

    @PatchMapping("/submissions/{id}")
    public ApiResponse<SkillVerificationSubmission> reviewSubmission(
            @AuthenticationPrincipal User mentor,
            @PathVariable Long id,
            @RequestBody ReviewSubmissionRequest req) {
        SkillVerificationSubmission submission = submissionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Submission not found"));

        if (!submission.getTask().getMentor().getId().equals(mentor.getId())) {
            throw new IllegalArgumentException("Only task mentor can review submission");
        }

        submission.setStatus(req.status());
        submission.setReviewNote(req.reviewNote());
        SkillVerificationSubmission saved = submissionRepository.save(submission);

        if (req.status() == SubmissionStatus.APPROVED) {
            User learner = submission.getLearner();
            learner.setVerifiedSkills(
                    appendVerifiedSkill(learner.getVerifiedSkills(), submission.getTask().getSkillName()));
            userRepository.save(learner);
        }

        return new ApiResponse<>("Submission reviewed", saved);
    }

    private static String appendVerifiedSkill(String verifiedSkills, String skillName) {
        List<String> skills = new ArrayList<>();
        String existing = verifiedSkills == null ? "" : verifiedSkills.trim();
        if (!existing.isEmpty()) {
            for (String value : existing.split(",")) {
                String trimmed = value.trim();
                if (!trimmed.isEmpty()) {
                    skills.add(trimmed);
                }
            }
        }

        String cleanedSkill = skillName == null ? "" : skillName.trim();
        if (!cleanedSkill.isEmpty()) {
            boolean alreadyExists = skills.stream().anyMatch(skill -> skill.equalsIgnoreCase(cleanedSkill));
            if (!alreadyExists) {
                skills.add(cleanedSkill);
            }
        }

        return String.join(", ", skills);
    }

/**
 * Immutable data carrier for create task request.
 */
    public record CreateTaskRequest(String skillName, String title, String instructions, Boolean active) {
    }

/**
 * Immutable data carrier for submit task request.
 */
    public record SubmitTaskRequest(String submissionText) {
    }

/**
 * Immutable data carrier for review submission request.
 */
    public record ReviewSubmissionRequest(SubmissionStatus status, String reviewNote) {
    }
}
