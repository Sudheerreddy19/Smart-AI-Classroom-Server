package com.finalYear.smartClassRoom.dto.response;

import com.finalYear.smartClassRoom.dto.request.StudentImportRow;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StudentImportResult {
    private int totalRows;
    private int imported;
    private int skipped;
    private int failed;
    @Builder.Default
    private List<String> errors = new ArrayList<>();
    @Builder.Default
    private List<StudentImportRow> rows = new ArrayList<>();
    private boolean canImport;
}
