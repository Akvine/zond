package ru.akvine.zond.rules.resources;

import com.github.javaparser.ast.Node;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractTransactionalBlockingCallRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.OperationIndex;

import java.util.Optional;

@Component
public class TransactionalFileIoRule extends AbstractTransactionalBlockingCallRule {
    @Override
    public String code() {
        return RuleCodes.TRANSACTIONAL_FILE_IO_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет файловые операции внутри @Transactional-методов";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.RESOURCE;
    }

    @Override
    protected Optional<String> describeBlockingCall(Node node, OperationIndex operations) {
        return operations.file(node);
    }

    @Override
    protected String message(String location, String call) {
        return "Файловая операция '" + call + "' внутри " + location + ": транзакция"
                + " и соединение с БД удерживаются все время работы с диском, а откат транзакции файл не вернет;"
                + " вынесите работу с файлами за пределы транзакции";
    }
}
