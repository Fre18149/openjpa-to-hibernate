package io.github.openjpacompat;

import javax.persistence.AttributeConverter;
import javax.persistence.Converter;

/**
 * OpenJPA's DBDictionary stores char/Character fields as numbers (storeCharsAsNumbers=true by default).
 * Applied by the migration to every char/Character attribute unless the dictionary disabled it.
 */
@Converter
public class CharAsNumberConverter implements AttributeConverter<Character, Integer> {

    @Override
    public Integer convertToDatabaseColumn(Character attribute) {
        return attribute == null ? null : (int) attribute.charValue();
    }

    @Override
    public Character convertToEntityAttribute(Integer dbData) {
        return dbData == null ? null : (char) dbData.intValue();
    }
}
