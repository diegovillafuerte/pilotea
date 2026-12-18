package mx.kompara.data.di

import android.content.Context
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import mx.kompara.data.db.KomparaDatabase
import mx.kompara.data.db.KomparaMigrations
import mx.kompara.data.db.dao.AggregateDao
import mx.kompara.data.db.dao.CarCostDao
import mx.kompara.data.db.dao.CostProfileDao
import mx.kompara.data.db.dao.FiscalConfigDao
import mx.kompara.data.db.dao.FixtureReportDao
import mx.kompara.data.db.dao.OfferDao
import mx.kompara.data.db.dao.OfferPresentationDao
import mx.kompara.data.db.dao.PopulationStatDao
import mx.kompara.data.db.dao.ShiftDao
import mx.kompara.data.db.dao.TelemetryCounterDao
import mx.kompara.data.db.dao.TripDao
import javax.inject.Singleton

/**
 * Provides the [KomparaDatabase] singleton and its DAOs to the rest of the app.
 */
@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): KomparaDatabase =
        Room.databaseBuilder(context, KomparaDatabase::class.java, KomparaDatabase.NAME)
            .addMigrations(*KomparaMigrations.ALL)
            .build()

    @Provides
    fun provideLocalDataDao(db: KomparaDatabase): mx.kompara.data.db.dao.LocalDataDao = db.localDataDao()

    @Provides
    fun provideOfferDao(db: KomparaDatabase): OfferDao = db.offerDao()

    @Provides
    fun provideOfferPresentationDao(db: KomparaDatabase): OfferPresentationDao = db.offerPresentationDao()

    @Provides
    fun provideTripDao(db: KomparaDatabase): TripDao = db.tripDao()

    @Provides
    fun provideShiftDao(db: KomparaDatabase): ShiftDao = db.shiftDao()

    @Provides
    fun provideCarCostDao(db: KomparaDatabase): CarCostDao = db.carCostDao()

    @Provides
    fun provideCostProfileDao(db: KomparaDatabase): CostProfileDao = db.costProfileDao()

    @Provides
    fun provideTelemetryCounterDao(db: KomparaDatabase): TelemetryCounterDao =
        db.telemetryCounterDao()

    @Provides
    fun provideFixtureReportDao(db: KomparaDatabase): FixtureReportDao = db.fixtureReportDao()

    @Provides
    fun provideAggregateDao(db: KomparaDatabase): AggregateDao = db.aggregateDao()

    @Provides
    fun providePopulationStatDao(db: KomparaDatabase): PopulationStatDao = db.populationStatDao()

    @Provides
    fun provideFiscalConfigDao(db: KomparaDatabase): FiscalConfigDao = db.fiscalConfigDao()

    @Provides
    fun provideMonthlyIncentiveDao(db: KomparaDatabase): mx.kompara.data.db.dao.MonthlyIncentiveDao = db.monthlyIncentiveDao()

    @Provides
    fun provideFixedExpenseDao(db: KomparaDatabase): mx.kompara.data.db.dao.FixedExpenseDao = db.fixedExpenseDao()
}
