package com.finalYear.smartClassRoom.dto.request;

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
public class StudentImportRow {
    private int rowNumber;
    private String firstName;
    private String lastName;
    private String email;
    private String rollNumber;
    private String phone;
    private String department;
    private String semester;
    private String dateOfBirth; // dd-MM-yyyy
    private String guardianName;
    private String guardianPhone;
    private String address;

    private boolean valid;
    @Builder.Default
    private List<String> validationErrors = new ArrayList<>();
}
