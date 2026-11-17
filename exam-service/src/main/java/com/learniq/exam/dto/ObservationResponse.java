package com.learniq.exam.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ObservationResponse {

    private UUID id;
    private UUID teacherId;
    private String teacherName;
    private String teacherRole;
    private UUID classroomId;
    private UUID subjectId;
    private String subjectName;
    private UUID examId;
    private String content;
    private List<String> tags;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
