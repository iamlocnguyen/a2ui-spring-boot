package com.a2ui.springboot.entity;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter
public class MessageRoleConverter implements AttributeConverter<MessageRole, String> {

    @Override
    public String convertToDatabaseColumn(MessageRole role) {
        return role == null ? null : role.value();
    }

    @Override
    public MessageRole convertToEntityAttribute(String dbValue) {
        return MessageRole.fromValue(dbValue);
    }
}
