package net.sf.timecult.ui.swt.calendar;

import java.text.ParseException;
import java.util.Calendar;

import org.eclipse.swt.SWT;
import org.eclipse.swt.events.SelectionAdapter;
import org.eclipse.swt.events.SelectionEvent;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DateTime;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

import net.sf.timecult.ui.swt.SWTDialog;
import net.sf.timecult.util.Formatter;

public class CalendarDialog extends SWTDialog {

    private DateTime dateTime;
    private ICalendarDialogListener listener;
    private Calendar calendar;
    private Text dateField;

    public CalendarDialog(Shell parent, Text dateField) {
        super(parent, true);
        this.dateField = dateField;
    }

    @Override
    protected Composite createContentPanel(Shell shell) {
        Composite contentPanel = new Composite(shell, SWT.NONE);
        GridLayout gl = new GridLayout();
        contentPanel.setLayout(gl);

        dateTime = new DateTime(contentPanel, SWT.CALENDAR);
        dateTime.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        initDateFromField();
        updateCalendar();

        dateTime.addSelectionListener(new SelectionAdapter() {
            @Override
            public void widgetSelected(SelectionEvent evt) {
                updateCalendar();
            }

            @Override
            public void widgetDefaultSelected(SelectionEvent evt) {
                updateCalendar();
                if (handleOk() && getShell() != null && !getShell().isDisposed()) {
                    getShell().setVisible(false);
                }
            }
        });

        return contentPanel;
    }

    private void initDateFromField() {
        if (dateField == null || dateField.isDisposed()) {
            return;
        }
        String text = dateField.getText();
        if (text == null || text.isEmpty()) {
            return;
        }
        try {
            Calendar initial = Calendar.getInstance();
            initial.setTime(Formatter.parseDateString(text));
            dateTime.setDate(
                initial.get(Calendar.YEAR),
                initial.get(Calendar.MONTH),
                initial.get(Calendar.DAY_OF_MONTH));
        }
        catch (ParseException ignored) {
            // Keep DateTime's default (today's date) when field is not a valid date
        }
    }

    private void updateCalendar() {
        Calendar cal = Calendar.getInstance();
        cal.set(dateTime.getYear(), dateTime.getMonth(), dateTime.getDay());
        this.calendar = cal;
    }

    @Override
    protected String getTitle() {
        return "Calendar"; //TODO: Localize
    }

    @Override
    protected boolean handleOk() {
        if (dateTime != null && !dateTime.isDisposed()) {
            updateCalendar();
        }
        if (this.listener != null) {
            this.listener.dateSelected(this.calendar, this.dateField);
        }
        return true;
    }

    public void setListener(ICalendarDialogListener listener) {
        this.listener = listener;
    }

}
