package com.localhub.auth.dto;

import com.localhub.common.text.TextNormalizer;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RegisterRequest (
        @NotBlank(message = "邮箱不能为空")
        @Email(message = "邮箱格式不正确")
        @Size(max = 255, message = "邮箱长度不能超过255个字符")
        String email,

        @NotBlank(message = "密码不能为空")
        String password,

        @NotBlank(message = "确认密码不能为空")
        String confirmPassword
) {


    public RegisterRequest{
        email = TextNormalizer.trimToNull(email);
    }

    @Override
    public String toString(){
        return "RegisterRequest[credentials=REDACTED]";
    }


}
