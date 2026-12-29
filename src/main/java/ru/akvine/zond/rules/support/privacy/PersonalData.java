package ru.akvine.zond.rules.support.privacy;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Контакт и факторы идентификации. Номер из журнала операций не считается телефоном только по длине. */
public final class PersonalData {
    public enum Category {
        EMAIL("адрес электронной почты"),
        SERVICE_EMAIL("служебный адрес электронной почты"),
        PHONE("номер телефона"),
        CARD("номер банковской карты"),
        CVV("проверочный код карты"),
        PASSPORT("номер паспорта"),
        TAX_ID("ИНН физического лица"),
        PENSION_ID("СНИЛС"),
        NATIONAL_ID("номер документа"),
        ACCOUNT("банковский счёт"),
        BIRTH_DATE("дата рождения"),
        FULL_NAME("имя человека"),
        RESIDENCE("адрес проживания");

        private final String label;

        private Category(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public record Address(int start, int end, boolean example, boolean service) {
    }

    private static final Set<String> ROLES = Set.of("noreply", "donotreply", "mailerdaemon", "postmaster",
            "support", "contact", "team", "info", "abuse", "help", "office", "security", "admin", "alerts",
            "webmaster", "notification", "notifications", "feedback", "sales", "robot", "bot", "billing", "devops");
    private static final Set<String> EXAMPLES = Set.of("example.org", "example.net", "example.com", "domain.tld");
    private static final Set<String> SAMPLE_SUFFIXES = Set.of("example", "invalid", "test", "localhost");
    private static final Pattern NON_DATA = Pattern.compile(
            "(?i)masked|masking|redacted|anonymi[sz]ed|hash(?:ed)?|digest|fingerprint|encrypted|obfuscated|"
                    + "verify|validate|sendemail|sendmail|emailtemplate|enableemail|emailnotification");
    private static final DateTimeFormatter RUSSIAN_DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern DECORATION = Pattern.compile("[\\s()+./-]");
    private static final Pattern ACCOUNT = Pattern.compile("[A-Z]{2}\\d{2}[0-9A-Z]{11,30}");
    private static final Pattern SEQUENCE = Pattern.compile("(\\d)\\1{5,}");

    private PersonalData() {
    }

    public static void addresses(String text, Consumer<Address> sink) {
        ContactText.addresses(text, sink);
    }

    /** Каждый символ @ проверяется в ограниченном окне, даже в очень длинной строке без разделителей. */
    public static void plainAddresses(String text, Consumer<Address> sink) {
        for (int at = text.indexOf('@'); at >= 0; at = text.indexOf('@', at + 1)) {
            int start = localStart(text, at);
            int end = at + 1;
            while (end < text.length() && end - at <= 254 && hostCharacter(text.charAt(end))) {
                end++;
            }
            if (end > at + 1 && text.charAt(end - 1) == '.') {
                end--;
            }
            if (start == at || end == at + 1 || at - start > 64 || end - at > 254
                    || start > 0 && text.charAt(start - 1) == '@'
                    || end < text.length() && text.charAt(end) == '@') {
                continue;
            }
            String local = text.substring(start, at);
            String host = text.substring(at + 1, end).toLowerCase(Locale.ROOT);
            if (local.startsWith(".") || local.endsWith(".") || local.contains("..") || !validHost(host)) {
                continue;
            }
            int plus = local.indexOf('+');
            String role = CredentialValues.compact(plus > 0 ? local.substring(0, plus) : local);
            boolean sample = SAMPLE_SUFFIXES.contains(host.substring(host.lastIndexOf('.') + 1))
                    || EXAMPLES.contains(host) || host.endsWith(".example.com") || host.endsWith(".example.net")
                    || host.endsWith(".example.org");
            sink.accept(new Address(start, end, sample, ROLES.contains(role)));
        }
    }

    public static int localStart(String text, int at) {
        if (at >= 4 && text.charAt(at - 1) == '"') {
            for (int i = at - 2; i >= Math.max(0, at - 64); i--) {
                char next = text.charAt(i);
                if (next == '"' && (i == 0 || text.charAt(i - 1) != '\\')) {
                    return i < at - 2 && !text.substring(i + 1, at - 1).isBlank() ? i : at;
                }
                if (Character.isISOControl(next)) {
                    break;
                }
            }
            return at;
        }
        int start = at;
        while (start > 0 && at - start <= 64 && localCharacter(text.charAt(start - 1))) {
            start--;
        }
        if (start < at && text.charAt(start) == '\'') {
            start++;
        }
        return start;
    }

    public static boolean validHost(String domain) {
        int dot = domain.lastIndexOf('.');
        if (dot < 1 || dot + 3 > domain.length()) {
            return false;
        }
        String suffix = domain.substring(dot + 1);
        if (!suffix.startsWith("xn--") && !suffix.chars().allMatch(Character::isLetter)) {
            return false;
        }
        for (String part : domain.split("\\.", -1)) {
            if (part.isEmpty() || part.length() > 63 || part.startsWith("-") || part.endsWith("-")) {
                return false;
            }
        }
        return true;
    }

    public static boolean localCharacter(char c) {
        return Character.isLetterOrDigit(c) || Character.getType(c) == Character.NON_SPACING_MARK
                || "._%+-'".indexOf(c) >= 0;
    }

    public static boolean hostCharacter(char c) {
        return Character.isLetterOrDigit(c) || c == '.' || c == '-';
    }

    public static boolean userInfo(String value, Address match) {
        // Ограничиваем поиск текущей частью URI. Иначе строка из тысяч адресов требует квадратичного обхода.
        for (int i = match.start() - 1; i >= Math.max(0, match.start() - 1536); i--) {
            char current = value.charAt(i);
            if (current == '/') {
                if (i >= 2 && value.charAt(i - 1) == '/' && value.charAt(i - 2) == ':') {
                    return true;
                }
                break;
            }
            if (current == '?' || current == '#' || current == '@' || current == '"' || current == '\''
                    || Character.isWhitespace(current)) {
                break;
            }
        }
        if (ContactText.remoteUser(value, match)) {
            return true;
        }
        if (value.startsWith("git@", match.start()) && match.end() < value.length()
                && value.charAt(match.end()) == ':') {
            return true;
        }
        return match.end() < value.length() && value.charAt(match.end()) == '/'
                && (match.start() == 0 || value.charAt(match.start() - 1) == ':');
    }

    public static Category named(String name) {
        if (name.isBlank() || name.length() > 256) {
            return null;
        }
        String key = CredentialValues.compact(name).replace(" ", "");
        if (NON_DATA.matcher(key).find() || technicalName(key)) {
            return null;
        }
        if (ends(key, "email", "emailaddress", "emailaddr", "электроннаяпочта")) {
            return Category.EMAIL;
        }
        if (ends(key, "phonenumber", "phone", "mobile", "mobilenumber", "msisdn", "телефон", "номертелефона")
                || key.equals("tel") || key.equals("telnr")) {
            return Category.PHONE;
        }
        if (ends(key, "cardnumber", "cardpan", "номеркарты")
                || identifier(name, "pan")) {
            return Category.CARD;
        }
        if (ends(key, "cvv", "cvc", "cvv2", "cvc2")) {
            return Category.CVV;
        }
        if (ends(key, "passportnumber", "passportseriesnumber", "passport", "паспорт", "номерпаспорта")) {
            return Category.PASSPORT;
        }
        if (ends(key, "snils", "снилс")) {
            return Category.PENSION_ID;
        }
        if (identifier(name, "inn") || ends(key, "инн", "taxpayerid", "taxid")) {
            return Category.TAX_ID;
        }
        if (ends(key, "ssn", "socialsecuritynumber", "nationalid")) {
            return Category.NATIONAL_ID;
        }
        if (ends(key, "iban", "bankaccountnumber", "расчетныйсчет")) {
            return Category.ACCOUNT;
        }
        if (ends(key, "dateofbirth", "birthdate", "датарождения") || identifier(name, "dob")) {
            return Category.BIRTH_DATE;
        }
        if (ends(key, "personfullname", "customerfullname", "patientfullname", "clientfullname",
                "userfullname", "employeefullname", "passengerfullname", "фамилияимяотчество", "фио")) {
            return Category.FULL_NAME;
        }
        if (ends(key, "residentialaddress", "homeaddress", "residenceaddress", "адреспроживания")) {
            return Category.RESIDENCE;
        }
        return null;
    }

    public static boolean technicalName(String key) {
        return ends(key, "microphone", "headphone", "smartphone", "softphone", "earphone", "gramophone",
                "saxophone", "automobile", "voicemail", "enablemobile", "ismobile", "ismobilephone");
    }

    /** У коротких имён проверяем границу слова. Например, span не является полем PAN. */
    public static boolean identifier(String name, String word) {
        int start = name.length() - word.length();
        if (start < 0 || !name.regionMatches(true, start, word, 0, word.length())) {
            return false;
        }
        if (start == 0 || !Character.isLetterOrDigit(name.charAt(start - 1))) {
            return true;
        }
        return Character.isUpperCase(name.charAt(start)) && Character.isLowerCase(name.charAt(start - 1));
    }

    public static boolean ends(String text, String... suffixes) {
        for (String suffix : suffixes) {
            if (text.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    public static boolean literal(Category type, String value) {
        if (type == null || value.length() > 48 || value.length() < 3) {
            return false;
        }
        if (type == Category.BIRTH_DATE) {
            return birthDate(value);
        }
        String digits = DECORATION.matcher(value).replaceAll("");
        if (type == Category.ACCOUNT) {
            return ACCOUNT.matcher(digits).matches() || digits.length() == 20 && numeric(digits);
        }
        if (!numeric(digits)) {
            return false;
        }
        int count = digits.length();
        return switch (type) {
            case PHONE -> count >= 10 && count <= 15 && !value.contains(".") && !value.contains("/");
            case CARD -> count >= 13 && count <= 19 && validCard(digits);
            case CVV -> count == 3 || count == 4;
            case PASSPORT -> count == 10;
            case TAX_ID -> count == 12 && taxChecksum(digits);
            case PENSION_ID -> count == 11 && pensionChecksum(digits);
            case NATIONAL_ID -> count == 9;
            default -> false;
        };
    }

    public static boolean birthDate(String text) {
        if (text.length() != 10) {
            return false;
        }
        DateTimeFormatter format = text.charAt(2) == '.' ? RUSSIAN_DATE : DateTimeFormatter.ISO_LOCAL_DATE;
        try {
            LocalDate date = LocalDate.parse(text, format);
            return date.getYear() >= 1850 && !date.isAfter(LocalDate.now());
        } catch (DateTimeException ignored) {
            return false;
        }
    }

    public static boolean numeric(String value) {
        return value.chars().allMatch(c -> c >= '0' && c <= '9') && !SEQUENCE.matcher(value).matches();
    }

    public static boolean validCard(String digits) {
        int sum = 0;
        boolean twice = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int digit = digits.charAt(i) - '0';
            if (twice) {
                digit *= 2;
            }
            sum += digit > 9 ? digit - 9 : digit;
            twice = !twice;
        }
        return sum % 10 == 0;
    }

    public static boolean taxChecksum(String digits) {
        return checkDigit(digits, 7, 2, 4, 10, 3, 5, 9, 4, 6, 8)
                && checkDigit(digits, 3, 7, 2, 4, 10, 3, 5, 9, 4, 6, 8);
    }

    public static boolean checkDigit(String digits, int... weights) {
        int sum = 0;
        for (int i = 0; i < weights.length; i++) {
            sum += (digits.charAt(i) - '0') * weights[i];
        }
        return digits.charAt(weights.length) - '0' == sum % 11 % 10;
    }

    public static boolean pensionChecksum(String digits) {
        int sum = 0;
        for (int i = 0; i < 9; i++) {
            sum += (digits.charAt(i) - '0') * (9 - i);
        }
        int checksum = sum % 101;
        return Integer.parseInt(digits.substring(9)) == (checksum == 100 ? 0 : checksum);
    }
}
